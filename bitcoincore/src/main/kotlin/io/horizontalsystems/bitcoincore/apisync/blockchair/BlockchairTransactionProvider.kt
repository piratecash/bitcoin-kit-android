package io.horizontalsystems.bitcoincore.apisync.blockchair

import io.horizontalsystems.bitcoincore.apisync.model.TransactionItem
import io.horizontalsystems.bitcoincore.core.IApiTransactionProvider
import io.horizontalsystems.bitcoincore.managers.ApiManagerException

class BlockchairTransactionProvider(
    val blockchairApi: Api,
    private val blockHashFetcher: IBlockHashFetcher
) : IApiTransactionProvider {

    private fun fillBlockHashes(items: List<TransactionItem>): List<TransactionItem> {
        val hashesMap = blockHashFetcher.fetch(items.map { it.blockHeight }.distinct())
        return items.mapNotNull { item ->
            hashesMap[item.blockHeight]?.let {
                item.copy(blockHash = it)
            }
        }
    }

    override fun transactions(addresses: List<String>, stopHeight: Int?): List<TransactionItem> =
        fillBlockHashes(blockchairApi.transactions(addresses, stopHeight))

    /** The items have no block hash yet, see [resolveBlockHashes]. */
    fun confirmedTransactions(addresses: List<String>, stopHeight: Int?): List<TransactionItem> =
        blockchairApi.transactions(addresses, stopHeight).filter { it.blockHeight > 0 }

    fun resolveBlockHashes(items: List<TransactionItem>): List<TransactionItem> {
        if (items.isEmpty()) return items

        val resolved = fillBlockHashes(items).filter { it.blockHash.isNotEmpty() }
        if (resolved.size < items.size) throw ApiManagerException.Other("Some confirmed transactions have no block hash")
        return resolved
    }
}
