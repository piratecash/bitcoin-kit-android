package io.horizontalsystems.bitcoincore.managers

import io.horizontalsystems.bitcoincore.DustCalculator
import io.horizontalsystems.bitcoincore.Fixtures
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.storage.UtxoFilters
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnspentOutputSelectorTest {
    private val sizeCalculator = TransactionSizeCalculator()
    private val dustCalculator = DustCalculator(1_000, sizeCalculator)
    private val unspentOutputProvider = FakeUnspentOutputProvider()
    private val selector = UnspentOutputSelector(sizeCalculator, dustCalculator, unspentOutputProvider)

    @Test
    fun select_providerExcludesFailedOutputs_selectsCleanOutput() {
        val failedOutput = createUnspentOutput(value = 20_000, failedToSpend = true)
        val cleanOutput = createUnspentOutput(value = 10_000)
        unspentOutputProvider.outputs = listOf(failedOutput, cleanOutput)

        val selectedInfo = selector.select(
            value = 5_000,
            memo = null,
            feeRate = FeeRate.perVByte(1),
            outputScriptType = ScriptType.P2WPKH,
            changeType = ScriptType.P2WPKH,
            senderPay = true,
            pluginDataOutputSize = 0,
            changeToFirstInput = false,
            filters = UtxoFilters(),
        )

        assertEquals(listOf(cleanOutput), selectedInfo.outputs)
    }

    @Test
    fun selectSingleNoChange_providerExcludesFailedOutputs_selectsCleanOutput() {
        val failedOutput = createUnspentOutput(value = 5_110, failedToSpend = true)
        val cleanOutput = createUnspentOutput(value = 5_110)
        unspentOutputProvider.outputs = listOf(failedOutput, cleanOutput)

        val selector = UnspentOutputSelectorSingleNoChange(
            sizeCalculator,
            dustCalculator,
            unspentOutputProvider,
        )
        val selectedInfo = selector.select(
            value = 5_000,
            memo = null,
            feeRate = FeeRate.perVByte(1),
            outputScriptType = ScriptType.P2WPKH,
            changeType = ScriptType.P2WPKH,
            senderPay = true,
            pluginDataOutputSize = 0,
            changeToFirstInput = false,
            filters = UtxoFilters(),
        )

        assertEquals(listOf(cleanOutput), selectedInfo.outputs)
    }

    @Test
    fun select_fractionalRate_feeCoversExactSize() {
        // One input: 110 vB without change, 141 vB with it.
        assertEquals(100_000L - 24, selectFrom(100_000, FeeRate(165)).let { it.recipientValue + checkNotNull(it.changeValue) })
        assertEquals(100_000L - 119, selectFrom(100_000, FeeRate(837)).let { it.recipientValue + checkNotNull(it.changeValue) })
    }

    @Test
    fun select_wholeRate_keepsTheOldFee() {
        val selected = selectFrom(100_000, FeeRate.perVByte(5))

        assertEquals(50_000L, selected.recipientValue)
        assertEquals(50_000L - 5 * 141, selected.changeValue)
    }

    @Test
    fun select_witnessWalletToLegacyRecipient_keepsChangeAboveItsOwnDust() {
        val selected = selectFrom(54_144, litecoinDust, outputType = ScriptType.P2PKH)

        assertEquals(4_000L, selected.changeValue)
    }

    @Test
    fun select_changeAtItsDustLimit_goesToFee() {
        // P2WPKH change limit is 2940; 144 vB with a P2PKH recipient and change.
        assertNull(selectFrom(50_000 + 144 + 2_940, litecoinDust, outputType = ScriptType.P2PKH).changeValue)
        assertEquals(2_941L, selectFrom(50_000 + 144 + 2_941, litecoinDust, outputType = ScriptType.P2PKH).changeValue)
    }

    @Test
    fun select_legacyWalletToWitnessRecipient_dropsChangeBelowLegacyDust() {
        // P2PKH input and change with a P2WPKH recipient: 223 vB. 500 is dust for P2PKH but not for P2WPKH.
        val selected = selectFrom(50_000 + 223 + 500, bitcoinDust, walletType = ScriptType.P2PKH)

        assertNull(selected.changeValue)
    }

    @Test
    fun select_changeToFirstInput_usesItsTypeForDust() {
        val selected = selectFrom(
            50_000 + 223 + 500,
            bitcoinDust,
            walletType = ScriptType.P2PKH,
            changeType = ScriptType.P2WPKH,
            changeToFirstInput = true
        )

        assertNull(selected.changeValue)
    }

    private val bitcoinDust = DustCalculator(3_000, sizeCalculator)
    private val litecoinDust = DustCalculator(30_000, sizeCalculator)

    private fun selectFrom(coin: Long, feeRate: FeeRate) = selectFrom(coin, bitcoinDust, feeRate = feeRate)

    private fun selectFrom(
        coin: Long,
        dustCalculator: DustCalculator,
        feeRate: FeeRate = FeeRate.perVByte(1),
        walletType: ScriptType = ScriptType.P2WPKH,
        outputType: ScriptType = ScriptType.P2WPKH,
        changeType: ScriptType = walletType,
        changeToFirstInput: Boolean = false
    ): SelectedUnspentOutputInfo {
        unspentOutputProvider.outputs = listOf(createUnspentOutput(coin, type = walletType))

        return UnspentOutputSelector(sizeCalculator, dustCalculator, unspentOutputProvider).select(
            value = 50_000,
            memo = null,
            feeRate = feeRate,
            outputScriptType = outputType,
            changeType = changeType,
            senderPay = true,
            pluginDataOutputSize = 0,
            changeToFirstInput = changeToFirstInput,
            filters = UtxoFilters(),
        )
    }

    private fun createUnspentOutput(
        value: Long,
        failedToSpend: Boolean = false,
        type: ScriptType = ScriptType.P2WPKH
    ): UnspentOutput {
        val transaction = Transaction(version = 2, lockTime = 0)
        val output = TransactionOutput(
            value = value,
            index = 0,
            script = byteArrayOf(),
            type = type,
            lockingScriptPayload = null,
        ).apply {
            this.failedToSpend = failedToSpend
            transactionHash = transaction.hash
        }

        return UnspentOutput(output, Fixtures.publicKey, transaction, null)
    }

    private class FakeUnspentOutputProvider : IUnspentOutputProvider {
        var outputs: List<UnspentOutput> = emptyList()

        override fun getSpendableUtxo(filters: UtxoFilters): List<UnspentOutput> {
            return outputs.filterNot { it.output.failedToSpend }
        }
    }
}
