package io.horizontalsystems.bitcoincore.models

/** Satoshis per 1000 vbytes: the unit nodes use, so rates below 1 sat/vB stay exact. */
data class FeeRate(val satPerKvByte: Long) : Comparable<FeeRate> {

    val ceilSatPerVByte: Int
        get() = ceilDiv(satPerKvByte, VBYTES_PER_KVBYTE).toInt()

    /** Rounded up: a fee is never below the rate. */
    fun fee(vBytes: Long): Long = ceilDiv(satPerKvByte * vBytes, VBYTES_PER_KVBYTE)

    operator fun plus(other: FeeRate) = FeeRate(satPerKvByte + other.satPerKvByte)

    operator fun times(factor: Int) = FeeRate(satPerKvByte * factor)

    override fun compareTo(other: FeeRate) = satPerKvByte.compareTo(other.satPerKvByte)

    companion object {
        private const val VBYTES_PER_KVBYTE = 1000L

        val ZERO = FeeRate(0)

        fun perVByte(sat: Int) = FeeRate(sat * VBYTES_PER_KVBYTE)

        /** The rate a transaction of this size really pays, rounded up. */
        fun ofFee(fee: Long, vBytes: Long) = FeeRate(ceilDiv(fee * VBYTES_PER_KVBYTE, vBytes))

        /** The lowest rate whose [fee] for this size reaches [minFee]. */
        fun reaching(minFee: Long, vBytes: Long) = FeeRate((minFee - 1) * VBYTES_PER_KVBYTE / vBytes + 1)

        private fun ceilDiv(numerator: Long, denominator: Long) = (numerator + denominator - 1) / denominator
    }
}
