package io.horizontalsystems.bitcoincore.rbf

import io.horizontalsystems.bitcoincore.models.Address
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.PublicKey

sealed class ReplacementType {
    /** A [feeRate] below what nodes accept is lifted to it. [reduceRecipient] is the last resort when no own coins can pay. */
    data class SpeedUp(val feeRate: FeeRate, val reduceRecipient: Boolean) : ReplacementType()
    data class Cancel(val address: Address, val publicKey: PublicKey, val minFee: Long) : ReplacementType()
}
