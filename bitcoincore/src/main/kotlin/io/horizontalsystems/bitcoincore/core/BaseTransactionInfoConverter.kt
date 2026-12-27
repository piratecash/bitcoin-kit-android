package io.horizontalsystems.bitcoincore.core

import io.horizontalsystems.bitcoincore.crypto.Bech32Segwit
import io.horizontalsystems.bitcoincore.exceptions.AddressFormatException
import io.horizontalsystems.bitcoincore.extensions.toReversedHex
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.InvalidTransaction
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionInfo
import io.horizontalsystems.bitcoincore.models.TransactionInputInfo
import io.horizontalsystems.bitcoincore.models.TransactionMetadata
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.models.TransactionOutputInfo
import io.horizontalsystems.bitcoincore.models.TransactionStatus
import io.horizontalsystems.bitcoincore.models.rbfEnabled
import io.horizontalsystems.bitcoincore.storage.FullTransactionInfo
import io.horizontalsystems.bitcoincore.storage.InputWithPreviousOutput
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.scripts.OP_RETURN
import io.horizontalsystems.bitcoincore.transactions.scripts.Script
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType

class BaseTransactionInfoConverter(
    private val pluginManager: PluginManager,
    private val sizeCalculator: TransactionSizeCalculator
) {

    fun transactionInfo(fullTransaction: FullTransactionInfo): TransactionInfo {
        val transaction = fullTransaction.header

        if (transaction.status == Transaction.Status.INVALID) {
            (transaction as? InvalidTransaction)?.let {
                return getInvalidTransactionInfo(it, fullTransaction.metadata)
            }
        }

        val inputsInfo = mutableListOf<TransactionInputInfo>()
        val outputsInfo = mutableListOf<TransactionOutputInfo>()

        fullTransaction.inputs.forEach { input ->
            var mine = false
            var value: Long? = null

            if (input.previousOutput != null) {
                value = input.previousOutput.value
                if (input.previousOutput.publicKeyPath != null) {
                    mine = true
                }
            }

            inputsInfo.add(
                TransactionInputInfo(
                    mine,
                    value,
                    input.walletAddress(),
                    "${input.input.previousOutputTxHash.toReversedHex()}:${input.input.previousOutputIndex}"
                )
            )
        }

        fullTransaction.outputs.forEach { output ->
            val outputInfo = TransactionOutputInfo(mine = output.publicKeyPath != null,
                    changeOutput = output.changeOutput,
                    value = output.value,
                    address = output.address,
                    memo = parseMemo(output),
                    pluginId = output.pluginId,
                    pluginDataString = output.pluginData,
                    pluginData = pluginManager.parsePluginData(output, transaction.timestamp))

            outputsInfo.add(outputInfo)
        }

        val rbfEnabled = fullTransaction.inputs.any { it.input.rbfEnabled }

        return TransactionInfo(
            uid = transaction.uid,
            transactionHash = transaction.hash.toReversedHex(),
            transactionIndex = transaction.order,
            inputs = inputsInfo,
            outputs = outputsInfo,
            amount = fullTransaction.metadata.amount,
            type = fullTransaction.metadata.type,
            fee = fullTransaction.metadata.fee,
            blockHeight = fullTransaction.block?.height,
            timestamp = transaction.timestamp,
            status = TransactionStatus.getByCode(transaction.status) ?: TransactionStatus.NEW,
            conflictingTxHash = transaction.conflictingTxHash?.toReversedHex(),
            rbfEnabled = rbfEnabled,
            feeRate = feeRate(fullTransaction)
        )
    }

    private fun feeRate(fullTransaction: FullTransactionInfo): FeeRate? {
        val fee = fullTransaction.metadata.fee ?: return null
        val previousOutputs = fullTransaction.inputs.map { it.previousOutput ?: return null }

        return FeeRate.ofFee(fee, sizeCalculator.transactionSize(previousOutputs, fullTransaction.outputs))
    }

    private fun parseMemo(output: TransactionOutput): String? {
        if (output.scriptType != ScriptType.NULL_DATA) return null
        val payload = output.lockingScriptPayload ?: return null
        val chunks = Script(payload).chunks
        if (chunks.size != 2 || chunks[0].opcode != OP_RETURN) return null

        return chunks[1].data?.let { String(it, Charsets.UTF_8) }
    }

    private fun InputWithPreviousOutput.walletAddress(): String? {
        if (previousOutput?.scriptType == ScriptType.UNKNOWN) return null

        val address = input.address?.takeIf { it.isNotBlank() } ?: return null
        if (previousOutput != null) return address

        return address.takeUnless { it.hasUnsupportedWitnessVersion() }
    }

    private fun String.hasUnsupportedWitnessVersion(): Boolean {
        if (!isPotentialBech32()) return false

        val witnessVersion = try {
            Bech32Segwit.decode(this).data.firstOrNull()?.toInt()
        } catch (e: AddressFormatException) {
            null
        }

        return witnessVersion != null && witnessVersion > MAX_SUPPORTED_WITNESS_VERSION
    }

    private fun String.isPotentialBech32(): Boolean {
        val separatorIndex = lastIndexOf(BECH32_SEPARATOR)
        return length in MIN_BECH32_LENGTH..MAX_BECH32_LENGTH &&
                separatorIndex >= 1 &&
                separatorIndex + MIN_BECH32_DATA_PART_LENGTH <= length &&
                BECH32_EXCLUDED_SEPARATOR !in this
    }

    private fun getInvalidTransactionInfo(
        transaction: InvalidTransaction,
        metadata: TransactionMetadata
    ): TransactionInfo {
        return try {
            TransactionInfo(transaction.serializedTxInfo)
        } catch (ex: Exception) {
            TransactionInfo(
                uid = transaction.uid,
                transactionHash = transaction.hash.toReversedHex(),
                transactionIndex = transaction.order,
                inputs = listOf(),
                outputs = listOf(),
                amount = metadata.amount,
                type = metadata.type,
                fee = metadata.fee,
                blockHeight = null,
                timestamp = transaction.timestamp,
                status = TransactionStatus.INVALID
            )
        }
    }

    private companion object {
        const val MAX_SUPPORTED_WITNESS_VERSION = 1
        const val MIN_BECH32_LENGTH = 8
        const val MAX_BECH32_LENGTH = 90
        const val MIN_BECH32_DATA_PART_LENGTH = 7
        const val BECH32_SEPARATOR = '1'
        const val BECH32_EXCLUDED_SEPARATOR = ':'
    }
}
