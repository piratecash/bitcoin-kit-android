package io.horizontalsystems.bitcoincore.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeeRateTest {

    @Test
    fun fee_wholeRate_isExactProduct() {
        assertEquals(5L * 141, FeeRate.perVByte(5).fee(141))
    }

    @Test
    fun fee_fractionalRate_roundsUp() {
        assertEquals(24L, FeeRate(165).fee(141)) // 23.265
        assertEquals(119L, FeeRate(837).fee(141)) // 118.017
        assertEquals(71L, FeeRate(500).fee(141)) // 70.5
    }

    @Test
    fun ceilSatPerVByte_fractionalRate_roundsUp() {
        assertEquals(2, FeeRate(1250).ceilSatPerVByte)
        assertEquals(1, FeeRate(100).ceilSatPerVByte)
        assertEquals(2, FeeRate(2000).ceilSatPerVByte)
    }

    @Test
    fun ofFee_inexactRate_neverUnderstatesIt() {
        assertEquals(FeeRate(504), FeeRate.ofFee(fee = 71, vBytes = 141)) // 503.546
        assertEquals(FeeRate(5000), FeeRate.ofFee(fee = 705, vBytes = 141))
    }

    @Test
    fun reaching_anyFee_isLowestRateThatPaysIt() {
        for (minFee in listOf(1L, 71L, 1108L, 1608L)) {
            val feeRate = FeeRate.reaching(minFee, vBytes = 277)

            assertTrue(feeRate.fee(277) >= minFee)
            assertTrue(FeeRate(feeRate.satPerKvByte - 1).fee(277) < minFee)
        }
    }

    @Test
    fun compareTo_ratesBelowOne_ordersThem() {
        assertEquals(FeeRate(837), listOf(FeeRate(375), FeeRate(837), FeeRate(100)).max())
    }
}
