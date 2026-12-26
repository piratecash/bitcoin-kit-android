package io.horizontalsystems.bitcoincore.apisync.blockchair

import co.touchlab.kermit.Logger
import com.eclipsesource.json.Json
import com.eclipsesource.json.JsonObject
import com.eclipsesource.json.JsonValue
import io.horizontalsystems.bitcoincore.apisync.model.AddressItem
import io.horizontalsystems.bitcoincore.apisync.model.BlockHeaderItem
import io.horizontalsystems.bitcoincore.apisync.model.TransactionItem
import io.horizontalsystems.bitcoincore.extensions.hexToByteArray
import io.horizontalsystems.bitcoincore.managers.ApiManager
import io.horizontalsystems.bitcoincore.managers.ApiManagerException
import io.horizontalsystems.bitcoincore.network.NetworkErrorListenerHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private val log = Logger.withTag("BlockchairApi")

class BlockchairApi(
    private val chainId: String,
    private val networkErrorListener: NetworkErrorListenerHolder? = null,
    private val apiManager: ApiManager = ApiManager(DEFAULT_HOST, networkErrorListener),
): Api {
    private val limit = 10000
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    init {
        dateFormat.timeZone = TimeZone.getTimeZone("GMT")
    }

    override fun transactions(addresses: List<String>, stopHeight: Int?): List<TransactionItem> {
        val transactionItemsMap = mutableMapOf<String, TransactionItem>()

        for (chunk in addresses.chunkedForRequest()) {
            val (addressItems, transactions) = fetchTransactions(chunk, stopHeight)

            for (transaction in transactions) {
                val blockHeight = transaction.blockId ?: continue
                val existing = transactionItemsMap[transaction.hash]

                val transactionItem: TransactionItem
                if (existing != null) {
                    transactionItem = existing
                } else {
                    transactionItem = TransactionItem(
                        blockHash = "",
                        blockHeight = blockHeight,
                        addressItems = mutableListOf(),
                        txHash = transaction.hash
                    )
                    transactionItemsMap[transaction.hash] = transactionItem
                }
                addressItems.firstOrNull { it.address == transaction.address }?.let { addressItem ->
                    transactionItem.addressItems += addressItem
                }
            }
        }
        return transactionItemsMap.values.toList()
    }

    override suspend fun getTransactions(hashes: List<String>): List<FullApiTransaction> {
        return hashes
            .chunked(10)
            .flatMap { fetchTransactionsByHashes(it) }
    }

    override fun blockHashes(heights: List<Int>): Map<Int, String> {
        val hashesMap = mutableMapOf<Int, String>()

        for (chunk in heights.chunked(10)) {
            val map = fetchBlockHashes(chunk)
            hashesMap += map
        }

        return hashesMap
    }

    override fun lastBlockHeader(): BlockHeaderItem {
        val params = "?limit=0"
        val url = "$chainId/stats"
        val response = apiManager.doOkHttpGet(url + params).asObject()
        val data = response.get("data").asObject()

        val height = data["best_block_height"].asInt()
        val hash = data["best_block_hash"].asString()
        val date = data["best_block_time"].asString()
        val timestamp = dateStringToTimestamp(date)
            ?: throw ApiManagerException.Other("Invalid block time: $date")

        return BlockHeaderItem(hash.hexToByteArray().reversedArray(), height, timestamp)
    }

    override fun broadcastTransaction(rawTransactionHex: String): JsonValue {
        val apiManager = ApiManager("https://api.blockchair.com", networkErrorListener)
        val url = "$chainId/push/transaction"

        val body = JsonObject().apply {
            this["data"] = Json.value(rawTransactionHex)
        }.toString()

        return apiManager.post(url, body)
    }

    private fun fetchTransactions(
        addresses: List<String>,
        stopHeight: Int?
    ): Pair<List<AddressItem>, List<Transaction>> {
        val addressItems = mutableListOf<AddressItem>()
        val transactions = mutableListOf<Transaction>()
        var offset = 0

        do {
            val data = fetchAddressesPage(addresses, offset) ?: break
            val page = data.get("transactions").asArray().map { it.asObject().toTransaction() }

            addressItems += data.get("addresses").asObject().map {
                AddressItem(script = it.value.asObject().getString("script_hex", ""), address = it.name)
            }
            transactions += page.filter { it.blockId == null || stopHeight == null || it.blockId > stopHeight }
            offset += page.size

            // The newest rows come first.
            val stopHeightReached = stopHeight != null && page.any { it.blockId in 1..stopHeight }
        } while (page.size == limit && !stopHeightReached)

        return Pair(addressItems, transactions)
    }

    private fun fetchAddressesPage(addresses: List<String>, offset: Int): JsonObject? =
        try {
            apiManager.doOkHttpGet(addressesUrl(addresses) + transactionsParams(offset)).asObject().get("data").asObject()
        } catch (error: ApiManagerException.Http404Exception) {
            if (!isAddressesNotFound(error.body)) throw error

            log.d { "Blockchair API: 404 for addresses ${addresses.joinToString(", ")}" }
            null
        }

    /** Any other 404 comes from a broken route and says nothing about the history. */
    private fun isAddressesNotFound(body: String?): Boolean =
        try {
            Json.parse(body).asObject().get("context").asObject().getInt("code", 0) == 404
        } catch (_: RuntimeException) {
            false
        }

    private fun JsonObject.toTransaction() = Transaction(
        hash = get("hash").asString(),
        blockId = get("block_id")?.asInt(),
        balanceChange = get("balance_change").asLong(),
        address = get("address").asString()
    )

    private suspend fun fetchTransactionsByHashes(hashes: List<String>): List<FullApiTransaction> =
        withContext(Dispatchers.IO) {
            try {
                val rawJson = apiManager.doOkHttpGetAsString("$chainId/dashboards/transactions/${hashes.joinToString(separator = ",")}")
                    ?: return@withContext emptyList()
                json.decodeFromString<BlockchairTransactionResponse>(rawJson).data.values.toList()
            } catch (http404Exception: ApiManagerException.Http404Exception) {
                emptyList()
            }
        }

    private fun dateStringToTimestamp(date: String): Long? {
        return try {
            dateFormat.parse(date)?.time?.let { it / 1000 }
        } catch (e: ParseException) {
            null
        }
    }

    private fun fetchBlockHashes(heights: List<Int>): Map<Int, String> {
        val params = "?limit=0"
        val url = "$chainId/dashboards/blocks/${heights.joinToString(separator = ",")}"
        val response = apiManager.doOkHttpGet(url + params).asObject()

        val map = mutableMapOf<Int, String>()
        val data = response.get("data").asObject()
        data.forEach { blockElement ->
            val block = blockElement.value.asObject()["block"].asObject()
            val blockHeight = block["id"].asInt()
            val blockHash = block["hash"].asString()
            map[blockHeight] = blockHash
        }
        return map
    }

    private fun addressesUrl(addresses: List<String>) =
        "$chainId/dashboards/addresses/${addresses.joinToString(separator = ",")}"

    private fun transactionsParams(offset: Int) =
        "?transaction_details=true&limit=$limit&offset=$offset"

    // An oversized HTTP/2 header is answered with GOAWAY, which drops the connection shared by every
    // coin, so a batch is bounded by request-target length and not by address count alone. The widest
    // offset is reserved because fetchTransactions re-requests the same chunk as it pages.
    private fun List<String>.chunkedForRequest(): List<List<String>> {
        val maxAddressesLength = MAX_REQUEST_TARGET_LENGTH -
            HOST_BASE_PATH_RESERVE -
            addressesUrl(emptyList()).length -
            transactionsParams(Int.MAX_VALUE).length

        val chunks = mutableListOf<MutableList<String>>()
        var length = 0

        for (address in this) {
            val chunk = chunks.lastOrNull()
            val grown = length + address.length + 1 // the comma separator
            if (chunk == null || chunk.size == MAX_ADDRESSES_PER_REQUEST || grown > maxAddressesLength) {
                chunks += mutableListOf(address)
                length = address.length
            } else {
                chunk += address
                length = grown
            }
        }

        return chunks
    }

    private data class Transaction(
        val hash: String,
        val blockId: Int?,
        val balanceChange: Long,
        val address: String
    )

    private companion object {
        const val DEFAULT_HOST = "https://api.blocksdecoded.com/v1/blockchair"
        const val MAX_ADDRESSES_PER_REQUEST = 100

        // Measured against the production host: a 5255 B target is served, 5444 B is refused.
        const val MAX_REQUEST_TARGET_LENGTH = 4000

        // ApiManager prepends the host's own base path, which is not visible from here.
        const val HOST_BASE_PATH_RESERVE = 128
    }
}
