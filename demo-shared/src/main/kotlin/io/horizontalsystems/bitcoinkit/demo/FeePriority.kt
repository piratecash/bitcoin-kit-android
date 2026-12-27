package io.horizontalsystems.bitcoinkit.demo

import io.horizontalsystems.bitcoincore.models.FeeRate

enum class FeePriority(val feeRate: FeeRate) {
    Low(FeeRate.perVByte(5000)),
    Medium(FeeRate.perVByte(7000)),
    High(FeeRate.perVByte(10000)),
}
