package io.horizontalsystems.piratecashkit

import io.horizontalsystems.bitcoincore.DustCalculator
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Test

class DustLimitJvmTest {

    @Test
    fun dust_payToPublicKeyHash_matchesNodeLimit() {
        for (network in listOf(MainNetPirateCash(), TestNetPirateCash())) {
            val dustCalculator = DustCalculator(network.dustRelayTxFee, TransactionSizeCalculator())

            assertEquals(546, dustCalculator.dust(ScriptType.P2PKH))
        }
    }
}
