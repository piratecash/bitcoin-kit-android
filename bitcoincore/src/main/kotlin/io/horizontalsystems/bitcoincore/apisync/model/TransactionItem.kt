package io.horizontalsystems.bitcoincore.apisync.model

data class TransactionItem(
    val blockHash: String,
    val blockHeight: Int,
    val addressItems: MutableList<AddressItem>,
    /** Null when the API does not tell which transaction the block was found for. */
    val txHash: String? = null
)
