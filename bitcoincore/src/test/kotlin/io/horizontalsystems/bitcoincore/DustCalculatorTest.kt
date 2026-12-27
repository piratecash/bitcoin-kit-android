package io.horizontalsystems.bitcoincore

import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Test

class DustCalculatorTest {

    @Test
    fun dust_bitcoinRelayFee_matchesNodeLimits() {
        val limits = mapOf(
            ScriptType.P2WPKH to 294,
            ScriptType.P2WSH to 330,
            ScriptType.P2TR to 330,
            ScriptType.P2SH to 540,
            ScriptType.P2WPKHSH to 540,
            ScriptType.P2PKH to 546
        )

        assertEquals(limits, limits.mapValues { (type, _) -> dust(dustRelayTxFee = 3000, type) })
    }

    @Test
    fun dust_litecoinRelayFee_isTenTimesHigher() {
        assertEquals(2940, dust(dustRelayTxFee = 30_000, ScriptType.P2WPKH))
        assertEquals(5460, dust(dustRelayTxFee = 30_000, ScriptType.P2PKH))
    }

    private fun dust(dustRelayTxFee: Int, type: ScriptType) =
        DustCalculator(dustRelayTxFee, TransactionSizeCalculator()).dust(type)
}
