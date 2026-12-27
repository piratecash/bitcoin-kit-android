package io.horizontalsystems.dashkit

import io.horizontalsystems.bitcoincore.DustCalculator
import io.horizontalsystems.bitcoincore.managers.UnspentOutputQueue
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DustLimitJvmTest {

    @Test
    fun dust_payToPublicKeyHash_matchesNodeLimit() {
        for (network in listOf(MainNetDash(), TestNetDash())) {
            val dustCalculator = DustCalculator(network.dustRelayTxFee, TransactionSizeCalculator())

            assertEquals(546, dustCalculator.dust(ScriptType.P2PKH))
        }
    }

    @Test
    fun calculate_changeBelowNodeLimit_goesToFee() {
        val transaction = Transaction()
        // One P2PKH input, recipient and change: 226 vB, so 400 is left for change.
        val coin = TransactionOutput(50_000L + 226 + 400, 0, byteArrayOf(), ScriptType.P2PKH)
        val sizeCalculator = TransactionSizeCalculator()
        val queue = UnspentOutputQueue(
            UnspentOutputQueue.Parameters(
                value = 50_000,
                senderPay = true,
                memo = null,
                feeRate = FeeRate.perVByte(1),
                outputsLimit = null,
                outputScriptType = ScriptType.P2PKH,
                changeType = ScriptType.P2PKH,
                pluginDataOutputSize = 0,
                changeToFirstInput = false,
            ),
            sizeCalculator,
            DustCalculator(MainNetDash().dustRelayTxFee, sizeCalculator)
        )
        queue.push(UnspentOutput(coin, PublicKey(), transaction, null))

        val selected = queue.calculate()

        assertNull(selected.changeValue)
        assertEquals(50_000L, selected.recipientValue)
    }
}
