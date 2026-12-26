package io.horizontalsystems.bitcoincore.transactions

import io.horizontalsystems.bitcoincore.WatchedTransactionManager
import io.horizontalsystems.bitcoincore.blocks.IBlockchainDataListener
import io.horizontalsystems.bitcoincore.core.HashBytes
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.core.inTopologicalOrder
import io.horizontalsystems.bitcoincore.managers.BloomFilterManager
import io.horizontalsystems.bitcoincore.managers.IIrregularOutputFinder
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionExtractor

class BlockTransactionProcessor(
    private val storage: IStorage,
    private val extractor: TransactionExtractor,
    private val publicKeyManager: IPublicKeyManager,
    private val irregularOutputFinder: IIrregularOutputFinder,
    private val dataListener: IBlockchainDataListener,
    private val conflictsResolver: TransactionConflictsResolver,
    private val invalidator: TransactionInvalidator
) {

    var transactionListener: WatchedTransactionManager? = null

    private fun resolveConflicts(fullTransaction: FullTransaction) {
        for (transaction in conflictsResolver.getTransactionsConflictingWithInBlockTransaction(fullTransaction)) {
            transaction.conflictingTxHash = fullTransaction.header.hash
            invalidator.invalidate(transaction)
        }
    }

    @Throws(BloomFilterManager.BloomFilterExpired::class)
    fun processReceived(transactions: List<FullTransaction>, block: Block, skipCheckBloomFilter: Boolean) {
        var needToUpdateBloomFilter = false

        val inserted = mutableListOf<Transaction>()
        val updated = mutableListOf<Transaction>()
        val updatedSpenders = mutableListOf<FullTransaction>()

        // when the same transaction came in merkle block and from another peer's mempool we need to process it serial
        synchronized(this) {
            for ((index, fullTransaction) in transactions.inTopologicalOrder().withIndex()) {
                val transaction = fullTransaction.header
                val existingTransaction = storage.getFullTransaction(transaction.hash)
                if (existingTransaction != null) {
                    extractor.extractStored(existingTransaction)
                    transactionListener?.onTransactionReceived(existingTransaction)
                    relay(existingTransaction.header, index, block)
                    resolveConflicts(fullTransaction)

                    val spenders = recalculatedSpenders(existingTransaction)
                    storage.updateTransactions(listOf(existingTransaction) + spenders)
                    updatedSpenders += spenders
                    updated.add(existingTransaction.header)

                    continue
                }

                extractor.extract(fullTransaction)
                transactionListener?.onTransactionReceived(fullTransaction)

                if (!transaction.isMine) {
                    conflictsResolver.getIncomingPendingTransactionsConflictingWith(fullTransaction).forEach { tx ->
                        tx.conflictingTxHash = fullTransaction.header.hash
                        invalidator.invalidate(tx)
                        needToUpdateBloomFilter = true
                    }

                    continue
                }

                relay(transaction, index, block)
                resolveConflicts(fullTransaction)


                val invalidTransaction = storage.getInvalidTransaction(transaction.hash)
                if (invalidTransaction != null) {
                    storage.moveInvalidTransactionToTransactions(invalidTransaction, fullTransaction)
                    updated.add(transaction)
                } else {
                    storage.addTransaction(fullTransaction)
                    inserted.add(transaction)
                }

                val spenders = recalculatedSpenders(fullTransaction)
                storage.updateTransactions(spenders)
                updatedSpenders += spenders

                if (!skipCheckBloomFilter) {
                    needToUpdateBloomFilter = needToUpdateBloomFilter ||
                            publicKeyManager.gapShifts() ||
                            irregularOutputFinder.hasIrregularOutput(fullTransaction.outputs)
                }
            }
        }

        notifyUpdated(updatedSpenders)

        if (inserted.isNotEmpty() || updated.isNotEmpty()) {
            if (!block.hasTransactions) {
                block.hasTransactions = true
                storage.updateBlock(block)

            }
            dataListener.onTransactionsUpdate(inserted, updated, block)
        }

        if (needToUpdateBloomFilter) {
            throw BloomFilterManager.BloomFilterExpired
        }
    }

    /** Returns false when the wallet has no such transaction in a valid block at this height, so it has to be downloaded. */
    fun recalculateStored(hash: ByteArray, blockHeight: Int): Boolean {
        val updated = synchronized(this) {
            val transaction = storage.getFullTransaction(hash)
                ?.takeIf { it.header.blockHash?.let(storage::getBlock)?.run { !stale && height == blockHeight } == true }
                ?: return false
            val linkedOutputs = transaction.linkedOutputsCount()
            if (!transaction.isChangedBy(extractor::recalculate)) return true

            val hasNewLinks = transaction.linkedOutputsCount() > linkedOutputs
            val spenders = if (hasNewLinks) recalculatedSpenders(transaction) else emptyList()
            // Saved together: nothing would look for a spender left behind by a killed process.
            (listOf(transaction) + spenders).also(storage::updateTransactions)
        }
        notifyUpdated(updated)
        return true
    }

    /** What a transaction sends is known only when its parents are stored and linked to the keys. */
    private fun recalculatedSpenders(transaction: FullTransaction): List<FullTransaction> =
        storage.getTransactionInputsByPrevOutputTxHash(transaction.header.hash)
            .distinctBy { HashBytes(it.transactionHash) }
            .mapNotNull { storage.getFullTransaction(it.transactionHash) }
            // A scan never comes to an unconfirmed spender, so its own outputs are linked here.
            .filter { it.isChangedBy(if (it.header.blockHash == null) extractor::recalculate else extractor::recalculateSpending) }

    private fun FullTransaction.isChangedBy(recalculate: (FullTransaction) -> Unit): Boolean {
        val before = extractedData()
        recalculate(this)
        return extractedData() != before
    }

    private fun FullTransaction.extractedData() = listOf(
        header.isMine, header.isOutgoing, metadata.type, metadata.amount, metadata.fee,
        outputs.map { it.publicKeyPath to it.scriptType }, inputs.map { it.address }
    )

    private fun FullTransaction.linkedOutputsCount() = outputs.count { it.publicKeyPath != null }

    /** Reads the headers again: the rest of the block could confirm or remove these transactions. */
    private fun notifyUpdated(transactions: List<FullTransaction>) =
        transactions.mapNotNull { storage.getTransaction(it.header.hash) }.forEach { transaction ->
            val block = transaction.blockHash?.let(storage::getBlock)
            dataListener.onTransactionsUpdate(emptyList(), listOf(transaction), block)
        }

    private fun relay(transaction: Transaction, order: Int, block: Block) {
        transaction.blockHash = block.headerHash
        transaction.timestamp = block.timestamp
        transaction.conflictingTxHash = null
        transaction.status = Transaction.Status.RELAYED
        transaction.order = order
    }

}
