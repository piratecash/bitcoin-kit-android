package io.horizontalsystems.bitcoincore.transactions

import co.touchlab.kermit.Logger
import io.horizontalsystems.bitcoincore.apisync.blockchair.Api
import io.horizontalsystems.bitcoincore.apisync.blockchair.FullApiTransaction
import io.horizontalsystems.bitcoincore.apisync.blockchair.walletRecipient
import io.horizontalsystems.bitcoincore.blocks.IBlockchainDataListener
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.extensions.toReversedHex
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class AddressExtractor(
    private val api: Api,
    private val storage: IStorage,
    private val dataListener: IBlockchainDataListener,
    private val logTag: String
) {
    private val log = Logger.withTag(logTag)

    // Volatile, and every entry point reads `stopped` only after publishing the scope: either we
    // observe the stop, or stop() observes the new scope and cancels it.
    @Volatile
    private var coroutineScope = createCoroutineScope()

    // Cancelling the scope alone does not hold: every entry point raises a new one, so a
    // transaction extracted from a late peer callback would reach the API right after stop().
    @Volatile
    private var stopped = false

    private val recheckedHashes: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun createCoroutineScope(): CoroutineScope {
        return CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, ex ->
                log.d(ex) { "" }
            }
        )
    }

    fun requestInputs(fullTransaction: FullTransaction) {
        requestInputs(listOf(fullTransaction))
    }

    fun requestInputsByHash(hashes: List<ByteArray>) {
        ensureScope()
        if (stopped) return

        coroutineScope.launch(Dispatchers.IO) {
            val transactions = hashes.mapNotNull { hash ->
                storage.getFullTransaction(hash)?.let { hash.toReversedHex() to it }
            }.toMap()

            requestInputsInternal(transactions.values.toList())
        }
    }

    fun requestInputs(fullTransactions: List<FullTransaction>) {
        ensureScope()
        if (stopped) return

        coroutineScope.launch(Dispatchers.IO) {
            requestInputsInternal(fullTransactions)
        }
    }

    internal suspend fun requestInputsInternal(fullTransactions: List<FullTransaction>) {
        val hashesToTransactions = fullTransactions
            .filter { it.header.isMine && !it.header.isOutgoing }
            .associateBy { it.header.hash.toReversedHex() }
            .filter { (hash, transaction) -> needsRequest(hash, transaction) }

        if (hashesToTransactions.isEmpty()) return

        val unprocessed = hashesToTransactions.keys.toMutableSet()
        try {
            val updated = mutableListOf<ByteArray>()

            api.getTransactions(hashesToTransactions.keys.toList()).forEach { apiTx ->
                val hash = apiTx.transaction.hash
                val fullTransaction = hashesToTransactions[hash] ?: return@forEach
                val changedInputs = updateInputsFromApi(fullTransaction, apiTx)
                if (changedInputs.isNotEmpty()) {
                    storage.updateInputAddresses(changedInputs)
                    updated += fullTransaction.header.hash
                }
                unprocessed -= hash
                recheckedHashes += hash
            }

            notifyUpdated(updated)
        } catch (e: Exception) {
            log.d(e) { "Failed to fetch batched transactions for inputs" }
        } finally {
            recheckedHashes.removeAll(unprocessed)
        }
    }

    private fun needsRequest(hash: String, transaction: FullTransaction): Boolean =
        transaction.hasEmptyInputAddresses() ||
                transaction.mayHaveMisattributedInputs() && recheckedHashes.add(hash)

    // The header is re-read: the transaction may have been confirmed while the request was running.
    private fun notifyUpdated(hashes: List<ByteArray>) {
        hashes.mapNotNull { storage.getTransaction(it) }
            .groupBy { it.blockHash?.toReversedHex() }
            .values
            .forEach { headers ->
                dataListener.onTransactionsUpdate(
                    inserted = emptyList(),
                    updated = headers,
                    block = headers.first().blockHash?.let { storage.getBlock(it) }
                )
            }
    }

    private fun updateInputsFromApi(
        fullTransaction: FullTransaction,
        apiTx: FullApiTransaction
    ): List<TransactionInput> {
        val firstApiInput = apiTx.inputs.firstOrNull()
        // For case when API doesn't return spendingTransactionHash and spendingSequence
        val matchByPosition = firstApiInput?.spendingTransactionHash.isNullOrEmpty() &&
                firstApiInput?.spendingSequence == 0L &&
                apiTx.inputs.size == fullTransaction.inputs.size
        val inputsByOutpoint = apiTx.inputs.associateBy { it.transactionHash to it.index }

        return fullTransaction.inputs.filterIndexed { position, input ->
            val apiInput = if (matchByPosition) {
                apiTx.inputs[position]
            } else {
                inputsByOutpoint[input.previousOutputTxHash.toReversedHex() to input.previousOutputIndex]
            }
            // A blank recipient says nothing about the input, so the stored address stays.
            apiInput != null && apiInput.recipient.isNotBlank() && input.changeAddress(apiInput.walletRecipient)
        }
    }

    private fun TransactionInput.changeAddress(newAddress: String?): Boolean {
        if (newAddress.orEmpty() == address.orEmpty()) return false
        address = newAddress
        return true
    }

    private fun ensureScope() {
        if (coroutineScope.coroutineContext[Job]?.isActive != true) {
            coroutineScope = createCoroutineScope()
        }
    }

    fun start() {
        stopped = false
    }

    fun stop() {
        stopped = true
        coroutineScope.cancel()
    }
}
