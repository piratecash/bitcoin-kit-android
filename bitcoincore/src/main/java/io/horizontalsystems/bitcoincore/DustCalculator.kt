package io.horizontalsystems.bitcoincore

import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType

/**
 * Calculates the minimum amount of BTC or "dust" required to broadcast a transaction and pay miner fees.
 * @param dustRelayTxFee
 * @param sizeCalculator
 *
 */
class DustCalculator(dustRelayTxFee: Int, val sizeCalculator: TransactionSizeCalculator) {
    private val dustRelayFeeRate = FeeRate(dustRelayTxFee.toLong())

    /**
     *@param type The ScriptType (Ex: P2PKH, P2WPKH, P2SH, etc.)
     *@return The minimum amount of satoshis required to make a transaction.
     */
    fun dust(type: ScriptType): Int {
        // Nodes count the cost of spending the output the same way for every witness program:
        // https://github.com/bitcoin/bitcoin/blob/v30.0/src/policy/policy.cpp#L26
        val spendingSize = when (type) {
            ScriptType.P2WPKH,
            ScriptType.P2WSH,
            ScriptType.P2TR,
            ScriptType.P2MR -> WITNESS_SPENDING_SIZE
            else -> LEGACY_SPENDING_SIZE
        }

        return dustRelayFeeRate.fee(sizeCalculator.outputSize(type) + spendingSize).toInt()
    }

    private companion object {
        const val WITNESS_SPENDING_SIZE = 67L
        const val LEGACY_SPENDING_SIZE = 148L
    }
}
