package io.horizontalsystems.bitcoincore.rbf

import io.horizontalsystems.bitcoincore.DustCalculator
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.core.PluginManager
import io.horizontalsystems.bitcoincore.extensions.toReversedByteArray
import io.horizontalsystems.bitcoincore.extensions.toReversedHex
import io.horizontalsystems.bitcoincore.managers.UnspentOutputProvider
import io.horizontalsystems.bitcoincore.models.Address
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.models.TransactionType
import io.horizontalsystems.bitcoincore.models.rbfEnabled
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.FullTransactionInfo
import io.horizontalsystems.bitcoincore.storage.InputToSign
import io.horizontalsystems.bitcoincore.storage.InputWithPreviousOutput
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.storage.UtxoFilters
import io.horizontalsystems.bitcoincore.transactions.TransactionConflictsResolver
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.builder.LockTimeSetter
import io.horizontalsystems.bitcoincore.transactions.builder.MutableTransaction
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionMetadataExtractor
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import io.horizontalsystems.bitcoincore.utils.IAddressConverter
import io.horizontalsystems.bitcoincore.utils.ShuffleSorter
import kotlin.math.min

class ReplacementTransactionBuilder(
    private val storage: IStorage,
    private val sizeCalculator: TransactionSizeCalculator,
    private val dustCalculator: DustCalculator,
    private val metadataExtractor: TransactionMetadataExtractor,
    private val pluginManager: PluginManager,
    private val unspentOutputProvider: UnspentOutputProvider,
    private val publicKeyManager: IPublicKeyManager,
    private val conflictsResolver: TransactionConflictsResolver,
    private val transactionSerializer: BaseTransactionSerializer,
    private val lockTimeSetter: LockTimeSetter,
    private val transactionVersion: Int,
    private val addressConverter: IAddressConverter,
    private val changeScriptType: ScriptType,
    private val incrementalRelayFeeRate: FeeRate
) {

    private class OriginalTransaction(
        val info: FullTransactionInfo,
        val utxo: List<TransactionOutput>,
        val size: Long,
        val feeRate: FeeRate,
        /** Everything the replacement evicts, the transaction itself included. */
        val replaced: List<FullTransactionInfo>
    ) {
        val replacedFee = replaced.sumOf { it.metadata.fee ?: 0 }
    }

    private class Candidate(val utxo: List<UnspentOutput>, val outputs: List<TransactionOutput>, val fee: Long)

    private inner class RequiredFee(
        private val original: OriginalTransaction,
        requestedRate: FeeRate = FeeRate.ZERO,
        private val minFee: Long = 0
    ) {
        private val feeRate = maxOf(requestedRate, original.feeRate + incrementalRelayFeeRate)

        fun forSize(size: Long) = maxOf(minFee, feeRate.fee(size), minReplacementFee(original, size))
    }

    private fun minReplacementFee(original: OriginalTransaction, size: Long) =
        original.replacedFee + incrementalRelayFeeRate.fee(size)

    // Signatures can be shorter than estimated, so the estimate understates the real rate; stored ones can't help, peer-fetched transactions lack witness.
    private fun originalFeeRate(originalFee: Long, originalSize: Long, utxo: List<TransactionOutput>) =
        FeeRate.ofFee(originalFee, originalSize - utxo.sumOf { signatureMargin(it.scriptType) })

    private fun signatureMargin(scriptType: ScriptType) =
        if (scriptType.isWitness) WITNESS_SIGNATURE_MARGIN else LEGACY_SIGNATURE_MARGIN

    private fun candidate(
        original: OriginalTransaction,
        utxo: List<UnspentOutput>,
        fixedOutputs: List<TransactionOutput>,
        outputs: List<TransactionOutput>,
        requiredFee: RequiredFee
    ): Candidate? {
        val previousOutputs = original.utxo + utxo.map { it.output }
        val size = sizeCalculator.transactionSize(previousOutputs = previousOutputs, outputs = fixedOutputs + outputs)

        val fee = previousOutputs.sumOf { it.value } - (fixedOutputs + outputs).sumOf { it.value }
        val required = requiredFee.forSize(size)

        if (fee == required || (fee > required && outputs.isEmpty())) {
            return Candidate(utxo, outputs, fee)
        }

        if (outputs.isEmpty()) {
            return null
        }

        val output = TransactionOutput(outputs.first())
        output.value = output.value + fee - required

        if (output.value > dustCalculator.dust(output.scriptType)) {
            return Candidate(utxo, listOf(output) + outputs.drop(1), required)
        }

        return null
    }

    private fun confirmedUtxoByValue() =
        unspentOutputProvider.getConfirmedSpendableUtxo(UtxoFilters()).sortedBy { it.output.value }

    private fun ownOutput(value: Long, address: Address, publicKey: PublicKey) =
        TransactionOutput(value = value, index = 0, address = address, publicKey = publicKey)

    private fun newChangeOutput(value: Long): TransactionOutput {
        val publicKey = publicKeyManager.changePublicKey()

        return ownOutput(value, addressConverter.convert(publicKey, changeScriptType), publicKey)
    }

    private fun incrementedSequence(inputWithPreviousOutput: InputWithPreviousOutput): Long {
        val sequence = inputWithPreviousOutput.input.sequence

        return when {
            inputWithPreviousOutput.previousOutput?.pluginId != null -> pluginManager.incrementedSequence(inputWithPreviousOutput)
            // Without the disable bit BIP68 reads the incremented value as "wait for this many confirmations".
            sequence and RELATIVE_LOCK_DISABLED == 0L -> RELATIVE_LOCK_DISABLED or (sequence + 1)
            else -> min(sequence + 1, 0xFFFFFFFF)
        }
    }

    private fun inputToSign(previousOutput: TransactionOutput, prevOutputPublicKey: PublicKey, sequence: Long): InputToSign {
        val transactionInput = TransactionInput(previousOutput.transactionHash, previousOutput.index.toLong(), sequence = sequence)

        return InputToSign(transactionInput, previousOutput, prevOutputPublicKey)
    }

    private fun setInputs(
        mutableTransaction: MutableTransaction,
        originalInputs: List<InputWithPreviousOutput>,
        additionalInputs: List<UnspentOutput>
    ) {
        additionalInputs.map { utxo ->
            mutableTransaction.addInput(inputToSign(previousOutput = utxo.output, prevOutputPublicKey = utxo.publicKey, sequence = 0x0))
        }

        pluginManager.processInputs(mutableTransaction)

        originalInputs.map { inputWithPreviousOutput ->
            val previousOutput =
                inputWithPreviousOutput.previousOutput ?: throw BuildError.InvalidTransaction("No previous output of original transaction")
            val publicKey = previousOutput.publicKeyPath?.let { publicKeyManager.getPublicKeyByPath(it) }
                ?: throw BuildError.InvalidTransaction("No public key of original transaction")
            mutableTransaction.addInput(inputToSign(previousOutput = previousOutput, publicKey, incrementedSequence(inputWithPreviousOutput)))
        }
    }

    private fun setOutputs(mutableTransaction: MutableTransaction, outputs: List<TransactionOutput>) {
        val sorted = ShuffleSorter().sortOutputs(outputs)
        sorted.forEachIndexed { index, transactionOutput ->
            transactionOutput.index = index
        }

        mutableTransaction.outputs = sorted
    }

    private fun mutableTransaction(
        original: OriginalTransaction,
        additionalInputs: List<UnspentOutput>,
        outputs: List<TransactionOutput>
    ): MutableTransaction {
        val mutableTransaction = MutableTransaction()
        mutableTransaction.transaction.version = transactionVersion
        setInputs(
            mutableTransaction = mutableTransaction,
            originalInputs = original.info.inputs,
            additionalInputs = additionalInputs
        )
        setOutputs(mutableTransaction, outputs)
        return mutableTransaction
    }

    /** The cheapest set of spare coins and own outputs that pays for a speed-up. */
    private inner class SpeedUpSearch(
        private val original: OriginalTransaction,
        private val fixedOutputs: List<TransactionOutput>,
        private val ownOutputs: List<TransactionOutput>,
        private val requiredFee: RequiredFee
    ) {
        private var cheapest: Candidate? = null

        // Stands in for a new change output, so no key is requested unless this candidate wins.
        private val changePlaceholder = TransactionOutput().apply { scriptType = changeScriptType }

        fun findCheapest(): Candidate? {
            if (tryCoins(emptyList())) return cheapest

            val spareCoins = confirmedUtxoByValue()
            for (count in 1..spareCoins.size) {
                if (tryCoins(spareCoins.take(count))) break
            }

            // The fee depends only on how many coins of each input size are added, so the most valuable ones are enough.
            tryGroups(
                groups = spareCoins.asReversed().groupBy { it.output.scriptType to it.output.redeemScript?.size }.values.toList(),
                coins = emptyList()
            )
            return cheapest
        }

        private fun tryGroups(groups: List<List<UnspentOutput>>, coins: List<UnspentOutput>) {
            val group = groups.firstOrNull() ?: return

            for (count in 0..group.size) {
                val extendedCoins = coins + group.take(count)
                if (count > 0 && tryCoins(extendedCoins)) return
                tryGroups(groups.drop(1), extendedCoins)
            }
        }

        /** True when these coins leave change: any more of them would only raise the fee. */
        private fun tryCoins(coins: List<UnspentOutput>): Boolean {
            val outputSets = (ownOutputs.size downTo 0).map { ownOutputs.takeLast(it) }
            // Tried last: on a fee tie the candidate without a new output must stay the winner.
            val newChange = if (coins.isEmpty()) emptyList() else listOf(listOf(changePlaceholder))

            val candidates = (outputSets + newChange).mapNotNull {
                candidate(original, coins, fixedOutputs, it, requiredFee)
            }
            cheapest = (listOfNotNull(cheapest) + candidates).minByOrNull { it.fee }

            return candidates.any { it.outputs.isNotEmpty() }
        }
    }

    private fun speedUpReplacement(original: OriginalTransaction, type: ReplacementType.SpeedUp): MutableTransaction? {
        // Such an output can depend on data a rebuilt transaction loses, as a Litecoin MWEB peg-in does.
        if (original.info.outputs.any { it.scriptType == ScriptType.UNKNOWN }) return null

        // If an output has a pluginId, it most probably has a time-locked value and it shouldn't be altered.
        val (myOutputs, foreignOutputs) = original.info.outputs.partition { it.publicKeyPath != null && it.pluginId == null }
        val sortedOutputs = myOutputs.sortedWith(compareBy({ !it.changeOutput }, { it.value }))
        // Sent to ourselves: the largest own output is the payment, a memo next to it is not a recipient.
        val ownPayment = if (foreignOutputs.all { it.scriptType == ScriptType.NULL_DATA }) sortedOutputs.takeLast(1) else emptyList()
        val fixedOutputs = foreignOutputs + ownPayment
        // The minimum rate comes from the original size: asked for it, a larger replacement owes only what nodes require.
        val requestedRate = type.feeRate.takeIf { it > minSpeedUpFeeRate(original) } ?: FeeRate.ZERO
        val requiredFee = RequiredFee(original, requestedRate)

        val cheapest = SpeedUpSearch(
            original = original,
            fixedOutputs = fixedOutputs,
            ownOutputs = sortedOutputs.dropLast(ownPayment.size),
            requiredFee = requiredFee
        ).findCheapest()

        val mutableTransaction = when {
            cheapest != null -> {
                val ownOutputs = cheapest.outputs.map { if (it.publicKeyPath == null) newChangeOutput(it.value) else it }
                mutableTransaction(original, cheapest.utxo, fixedOutputs + ownOutputs)
            }
            type.reduceRecipient -> reducedRecipient(original, requiredFee)?.let {
                mutableTransaction(original, emptyList(), listOf(it))
            }
            else -> null
        }

        return mutableTransaction?.also { lockTimeSetter.setLockTime(it) }
    }

    private fun reducedRecipient(original: OriginalTransaction, requiredFee: RequiredFee): TransactionOutput? {
        val outputs = original.info.outputs
        val recipient = outputs.singleOrNull { it.publicKeyPath == null } ?: return null
        if (outputs.any { it.pluginId != null || it.scriptType == ScriptType.NULL_DATA }) return null

        val size = sizeCalculator.transactionSize(previousOutputs = original.utxo, outputs = listOf(recipient))
        val value = original.utxo.sumOf { it.value } - requiredFee.forSize(size)
        if (value < dustCalculator.dust(recipient.scriptType)) return null

        return TransactionOutput(recipient).apply { this.value = value }
    }

    private fun cancelReplacement(original: OriginalTransaction, type: ReplacementType.Cancel): MutableTransaction? {
        val value = original.utxo.sumOf { it.value } - type.minFee
        if (value < dustCalculator.dust(type.address.scriptType)) return null

        val utxo = confirmedUtxoByValue()
        val outputs = listOf(ownOutput(value, type.address, type.publicKey))
        val requiredFee = RequiredFee(original, minFee = type.minFee)

        return (0..utxo.size)
            .mapNotNull { candidate(original, utxo.take(it), emptyList(), outputs, requiredFee) }
            .minByOrNull { it.fee }
            ?.let { mutableTransaction(original, it.utxo, it.outputs) }
    }

    private fun originalTransaction(info: FullTransactionInfo): OriginalTransaction {
        check(info.block == null) { throw BuildError.InvalidTransaction("Transaction already in block") }
        check(info.metadata.type != TransactionType.Incoming) { throw BuildError.InvalidTransaction("Can replace only outgoing transaction") }

        val fee = info.metadata.fee ?: throw BuildError.InvalidTransaction("No fee for original transaction")

        val utxo = info.inputs.mapNotNull { it.previousOutput }
        check(info.inputs.size == utxo.size) { throw BuildError.NoPreviousOutput }

        val size = sizeCalculator.transactionSize(previousOutputs = utxo, outputs = info.outputs)

        return OriginalTransaction(
            info = info,
            utxo = utxo,
            size = size,
            feeRate = originalFeeRate(fee, size, utxo),
            replaced = storage.getDescendantTransactionsFullInfo(info.header.hash)
        )
    }

    private fun isAlreadyReplaced(original: OriginalTransaction) =
        original.replaced.any { it.header.conflictingTxHash != null } ||
                conflictsResolver.isTransactionReplaced(original.info.fullTransaction)

    private fun replaceableTransaction(transactionHash: String): OriginalTransaction {
        val info = storage.getFullTransactionInfo(transactionHash.toReversedByteArray())
            ?: throw BuildError.InvalidTransaction("No FullTransactionInfo")
        val original = originalTransaction(info)

        check(info.inputs.any { it.input.rbfEnabled }) { throw BuildError.RbfNotEnabled }
        check(!isAlreadyReplaced(original)) { throw BuildError.InvalidTransaction("Already replaced") }

        return original
    }

    /** The lowest rate worth asking for; whether the wallet can pay it is known only after building. */
    fun minSpeedUpFeeRate(transactionHash: String): FeeRate =
        minSpeedUpFeeRate(replaceableTransaction(transactionHash))

    private fun minSpeedUpFeeRate(original: OriginalTransaction) = maxOf(
        original.feeRate + incrementalRelayFeeRate,
        FeeRate.reaching(minReplacementFee(original, original.size), original.size)
    )

    fun replacementTransaction(
        transactionHash: String,
        type: ReplacementType
    ): Triple<MutableTransaction, FullTransactionInfo, List<String>> {
        val original = replaceableTransaction(transactionHash)

        val mutableTransaction = when (type) {
            is ReplacementType.SpeedUp -> speedUpReplacement(original, type)
            is ReplacementType.Cancel -> {
                check(minReplacementFee(original, original.size) <= type.minFee) { throw BuildError.FeeTooLow }
                cancelReplacement(original, type)
            }
        }

        checkNotNull(mutableTransaction) { throw BuildError.UnableToReplace }

        val fullTransaction = mutableTransaction.build(transactionSerializer)
        metadataExtractor.extract(fullTransaction)
        val metadata = fullTransaction.metadata

        return Triple(
            mutableTransaction,
            FullTransactionInfo(
                block = null,
                header = mutableTransaction.transaction,
                inputs = mutableTransaction.inputsToSign.map {
                    InputWithPreviousOutput(it.input, it.previousOutput)
                },
                outputs = mutableTransaction.outputs,
                metadata = metadata,
                transactionSerializer
            ),
            original.replaced.map { it.metadata.transactionHash.toReversedHex() }
        )
    }

    fun cancelInfo(transactionHash: String, address: Address): ReplacementTransactionInfo? {
        val info = storage.getFullTransactionInfo(transactionHash.toReversedByteArray()) ?: return null
        val original = originalTransaction(info)
        if (isAlreadyReplaced(original)) return null

        val dustValue = dustCalculator.dust(address.scriptType).toLong()
        val dustOutput = TransactionOutput(value = dustValue, index = 0, address = address)

        val minFeeAmount = minReplacementFee(original, original.size)
        val maxFeeAmount = original.utxo.sumOf { it.value } - dustValue + confirmedUtxoByValue().sumOf { it.output.value }

        return if (minFeeAmount > maxFeeAmount) {
            null
        } else {
            ReplacementTransactionInfo(
                replacementTxMinSize = sizeCalculator.transactionSize(original.utxo, listOf(dustOutput)),
                feeRange = minFeeAmount..maxFeeAmount
            )
        }
    }

    sealed class BuildError : Throwable() {
        class InvalidTransaction(override val message: String) : BuildError()
        object NoPreviousOutput : BuildError()
        object FeeTooLow : BuildError()
        object RbfNotEnabled : BuildError()
        object UnableToReplace : BuildError()
    }

    private companion object {
        const val RELATIVE_LOCK_DISABLED = 0x80000000L

        // vbytes a signature can fall short of its estimate; witness bytes count as a quarter.
        const val LEGACY_SIGNATURE_MARGIN = 4L
        const val WITNESS_SIGNATURE_MARGIN = 1L
    }
}
