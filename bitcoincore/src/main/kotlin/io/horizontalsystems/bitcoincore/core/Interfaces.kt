package io.horizontalsystems.bitcoincore.core

import io.horizontalsystems.bitcoincore.BitcoinCore
import io.horizontalsystems.bitcoincore.apisync.model.TransactionItem
import io.horizontalsystems.bitcoincore.blocks.IPeerSyncListener
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.BlockHash
import io.horizontalsystems.bitcoincore.models.BlockHashPublicKey
import io.horizontalsystems.bitcoincore.models.InvalidTransaction
import io.horizontalsystems.bitcoincore.models.OrphanBlock
import io.horizontalsystems.bitcoincore.models.PeerAddress
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.SentTransaction
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionDataSortType
import io.horizontalsystems.bitcoincore.models.TransactionFilterType
import io.horizontalsystems.bitcoincore.models.TransactionInfo
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.network.peer.IInventoryItemsHandler
import io.horizontalsystems.bitcoincore.network.peer.IPeerTaskHandler
import io.horizontalsystems.bitcoincore.network.peer.Peer
import io.horizontalsystems.bitcoincore.network.peer.PeerGroup
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import io.horizontalsystems.bitcoincore.storage.FullTransactionInfo
import io.horizontalsystems.bitcoincore.storage.PublicKeyWithUsedState
import io.horizontalsystems.bitcoincore.storage.TransactionWithBlock
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.transactions.builder.MutableTransaction
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import io.horizontalsystems.hdwalletkit.HDKey
import java.math.BigInteger

interface IStorage {

    fun setTransactionSerializer(transactionSerializer: BaseTransactionSerializer)

    //  BlockchainState

    val initialRestored: Boolean?
    fun setInitialRestored(isRestored: Boolean)

    val pendingStopHeight: Int?
    fun savePendingStopHeight(height: Int)

    //  PeerAddress

    fun getLeastScoreFastestPeerAddressExcludingIps(ips: List<String>): PeerAddress?
    fun hasFreshPeerAddressesExcludingIps(ips: List<String>): Boolean
    fun deletePeerAddress(ip: String)
    fun setPeerAddresses(list: List<PeerAddress>)
    fun markConnected(ip: String, time: Long)

    fun getDiscoveredPeersCount(): Int
    fun addUnreachedHosts(host: String)
    fun getUnreachedHostCount(): Int

    //  BlockHash

    fun getBlockHashesSortedBySequenceAndHeight(limit: Int): List<BlockHash>
    fun hasBlockHash(headerHash: ByteArray): Boolean
    fun getBlockHashHeaderHashes(): List<ByteArray>
    fun getBlockHashHeaderHashes(except: List<ByteArray>): List<ByteArray>
    fun getLastBlockHash(): BlockHash?

    fun getApiBlockHashesCount(): Int
    fun getBlockchainBlockHashes(): List<BlockHash>
    fun getLastBlockchainBlockHash(): BlockHash?
    fun deleteBlockchainBlockHashes()
    fun deleteBlockHash(hash: ByteArray)
    fun addBlockHashes(hashes: List<BlockHash>)
    fun addBockHashPublicKeys(blockHashPublicKeys: List<BlockHashPublicKey>)

    //  Block

    fun getBlockByHeightStalePrioritized(height: Int): Block?

    fun getBlock(height: Int): Block?
    fun getBlock(hashHash: ByteArray): Block?
    fun getBlock(stale: Boolean, sortedHeight: String): Block?

    fun addOrphanBlock(block: OrphanBlock)
    fun getOrphanChild(parentHash: ByteArray): OrphanBlock?
    fun getOrphanBlocks(): List<OrphanBlock>
    fun getOrphanBlock(hashHash: ByteArray): OrphanBlock?
    fun deleteOrphanBlock(block: OrphanBlock)

    fun getBlocks(stale: Boolean): List<Block>
    fun getBlocks(heightGreaterThan: Int, sortedBy: String, limit: Int): List<Block>
    fun getBlocks(heightGreaterOrEqualTo: Int, stale: Boolean): List<Block>
    fun getBlocks(hashes: List<ByteArray>): List<Block>
    fun getBlocksChunk(fromHeight: Int, toHeight: Int): List<Block>

    fun addBlock(block: Block)
    fun saveBlock(block: Block)
    fun setBlockPartial(headerHash: ByteArray)

    fun blocksCount(headerHashes: List<ByteArray>? = null): Int
    fun lastBlock(): Block?
    fun downloadedTransactionsBestBlockHeight(): Int
    fun updateBlock(staleBlock: Block)
    fun deleteBlocks(blocks: List<Block>)
    fun deleteBlocksWithoutTransactions(toHeight: Int)
    fun unstaleAllBlocks()
    fun timestamps(from: Int, to: Int): List<Long>

    //  Transaction

    fun getFullTransactionInfo(transactions: List<TransactionWithBlock>): List<FullTransactionInfo>
    fun getFullTransactionInfo(
        fromTransaction: Transaction?,
        type: TransactionFilterType?,
        limit: Int?,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): List<FullTransactionInfo>

    fun getOldestTransactionTimestamp(type: TransactionFilterType?): Long?

    fun getFullTransactionInfo(txHash: ByteArray): FullTransactionInfo?

    fun getTransaction(hash: ByteArray): Transaction?
    fun getFullTransaction(hash: ByteArray): FullTransaction?
    fun getFullTransactions(transactions: List<Transaction>): List<FullTransaction>
    fun getValidOrInvalidTransaction(uid: String): Transaction?
    fun getTransactionOfOutput(output: TransactionOutput): Transaction?
    fun getTransactionOutputsCount(hash: ByteArray): Int
    fun addTransaction(transaction: FullTransaction)
    fun updateTransaction(transaction: Transaction)
    fun moveConflicts(loser: ByteArray, winner: ByteArray)
    fun updateTransactions(transactions: List<FullTransaction>)

    /** A copy that lacks a part of the transaction does not hash to its own id. */
    fun isComplete(transaction: FullTransaction): Boolean
    fun updateInputAddresses(inputs: List<TransactionInput>)
    fun getBlockTransactions(block: Block): List<Transaction>
    fun getNewTransactions(): List<FullTransaction>
    fun getNewTransaction(hash: ByteArray): Transaction?
    fun isRelayedTransactionExists(hash: ByteArray): Boolean
    fun isTransactionExists(hash: ByteArray): Boolean
    fun getConflictingTransactions(transaction: FullTransaction): List<Transaction>
    fun getRelayedPendingTransactions(status: Int): List<Transaction>
    fun getIncomingPendingTxHashes(): List<ByteArray>
    fun incomingPendingTransactionsExist(): Boolean
    fun deleteRelayedPendingTransactions(
        transactions: List<Transaction>,
        expectedStatus: Int = Transaction.Status.RELAYED
    ): List<Transaction>

    // Deletes only NEW transactions that have no SentTransaction record, i.e. transactions whose
    // bytes were never handed to the network. Re-checked atomically per transaction inside the
    // delete: a concurrent send that records a SentTransaction blocks the delete.
    fun deleteNewExpiredTransactions(transactions: List<Transaction>): List<Transaction>

    // InvalidTransaction

    fun getInvalidTransaction(hash: ByteArray): InvalidTransaction?
    fun getDescendantTransactionsFullInfo(txHash: ByteArray): List<FullTransactionInfo>
    fun getDescendantTransactions(txHash: ByteArray): List<Transaction>
    fun moveTransactionToInvalidTransactions(invalidTransactions: List<InvalidTransaction>)
    fun moveInvalidTransactionToTransactions(
        invalidTransaction: InvalidTransaction,
        toTransactions: FullTransaction
    )

    fun deleteAllInvalidTransactions()

    //  Transaction Output

    fun getUnspentOutputs(): List<UnspentOutput>
    fun getPreviousOutput(input: TransactionInput): TransactionOutput?
    fun getOutput(transactionHash: ByteArray, index: Int): TransactionOutput?
    fun getTransactionOutputs(transaction: Transaction): List<TransactionOutput>
    fun getOutputsOfPublicKey(publicKey: PublicKey): List<TransactionOutput>
    fun getMyOutputs(): List<TransactionOutput>
    fun getOutputsForBloomFilter(
        blockHeight: Int,
        irregularScriptTypes: List<ScriptType>
    ): List<TransactionOutput>

    // Transaction Input

    fun getTransactionInputs(transaction: Transaction): List<TransactionInput>
    fun getTransactionInputs(txHash: ByteArray): List<TransactionInput>
    fun getTransactionInputs(txHashes: List<ByteArray>): List<TransactionInput>
    fun getTransactionInputs(
        previousOutputTxHash: ByteArray,
        previousOutputIndex: Long
    ): List<TransactionInput>

    fun getTransactionInputsByPrevOutputTxHash(txHash: ByteArray): List<TransactionInput>

    // PublicKey

    fun getPublicKeyByScriptHashForP2PWKH(keyHash: ByteArray): PublicKey?
    fun getPublicKeyByKeyOrKeyHash(keyHash: ByteArray): PublicKey?
    fun getPublicKeyByHashP2TR(hashP2TR: ByteArray): PublicKey?

    fun getPublicKeys(): List<PublicKey>
    fun getPublicKeysUsed(): List<PublicKey>
    fun getPublicKeysUnused(): List<PublicKey>
    fun getPublicKeysWithUsedState(): List<PublicKeyWithUsedState>
    fun savePublicKeys(keys: List<PublicKey>)

    //  SentTransaction

    fun getSentTransaction(hash: ByteArray): SentTransaction?
    fun getSentTransactionHashes(): List<ByteArray>
    fun getExternalSentTransactions(): List<SentTransaction>
    fun addSentTransaction(transaction: SentTransaction)
    fun updateSentTransaction(transaction: SentTransaction)
    fun deleteSentTransaction(transaction: SentTransaction)

    // Atomically records a broadcast attempt only if the transaction is still pending (exists,
    // unmined, status == NEW): the pending check and the SentTransaction insert happen inside one
    // DB transaction, so this method and a concurrent deleteNewExpiredTransactions can never both
    // "win" - whichever commits first decides the outcome for the other. Returns false, writing
    // nothing, when the transaction was deleted or mined concurrently.
    fun recordBroadcastAttemptIfPending(transaction: SentTransaction): Boolean

    fun getChainWork(block: Block): BigInteger
}

interface ITransactionInfoConverter {
    var baseConverter: BaseTransactionInfoConverter

    fun transactionInfo(fullTransactionInfo: FullTransactionInfo): TransactionInfo
}

interface IApiTransactionProvider {
    fun transactions(addresses: List<String>, stopHeight: Int?): List<TransactionItem>
}

interface IPeerAddressManager {
    val listener: IPeerAddressManagerListener?
    val hasFreshIps: Boolean
    fun getIp(): String?
    fun refreshPeerAddresses()
    fun forgetCheckedSeeds() = Unit
    fun addIps(host: String?, ips: List<String>)
    fun addUnreachedHosts(host: String)
    fun markFailed(ip: String)
    fun markSuccess(ip: String)
    fun markConnected(peer: Peer)
}

interface IPeerAddressSource {
    /** IPv4 addresses to connect to. Called on an IO thread whenever the group needs more addresses. */
    suspend fun peerAddresses(): List<String>
}

interface IPeerAddressManagerListener {
    fun onAddAddress()
}

interface IConnectionManager {
    val isConnected: Boolean
    fun addListener(listener: IConnectionManagerListener)
    fun removeListener(listener: IConnectionManagerListener)
    fun onEnterForeground()
    fun onEnterBackground()
}

interface IConnectionManagerListener {
    fun onConnectionChange(isConnected: Boolean)
}

interface IRecipientSetter {
    fun setRecipient(
        mutableTransaction: MutableTransaction,
        toAddress: String,
        value: Long,
        pluginData: Map<Byte, IPluginData>,
        skipChecking: Boolean,
        memo: String?
    )
}

interface ITransactionDataSorterFactory {
    fun sorter(type: TransactionDataSortType): ITransactionDataSorter
}

interface ITransactionDataSorter {
    fun sortOutputs(outputs: List<TransactionOutput>): List<TransactionOutput>
    fun sortUnspents(unspents: List<UnspentOutput>): List<UnspentOutput>
}

interface IKitStateListener {
    fun onKitStateUpdate(state: BitcoinCore.KitState)
}

interface IInitialDownload : IPeerTaskHandler, IInventoryItemsHandler, PeerGroup.Listener {
    var listener: IBlockSyncListener?
    val syncPeer: Peer?
    val syncedPeers: List<Peer>

    fun addPeerSyncListener(peerSyncListener: IPeerSyncListener)
}

interface IApiSyncer {
    var listener: IApiSyncerListener?
    val willSync: Boolean

    fun sync()
    fun terminate()
}

interface IApiSyncerListener {
    fun onSyncSuccess()
    fun onTransactionsFound(count: Int)
    fun onSyncFailed(error: Throwable)
}

interface IBlockSyncListener {
    fun onBlockSyncFinished()
    fun onCurrentBestBlockHeightUpdate(height: Int, maxBlockHeight: Int)
    fun onBlockForceAdded()
    fun onAncestorRecovery()
}

interface IPrivateWallet {
    fun privateKey(account: Int, index: Int, external: Boolean): HDKey
}

interface IAccountWallet {
    val gapLimit: Int

    fun publicKey(index: Int, external: Boolean): PublicKey
    fun publicKeys(indices: IntRange, external: Boolean): List<PublicKey>
}

interface IPublicKeyManager {
    fun changePublicKey(): PublicKey
    fun receivePublicKey(): PublicKey
    fun usedExternalPublicKeys(change: Boolean): List<PublicKey>
    fun fillGap()
    fun addKeys(keys: List<PublicKey>)
    fun gapShifts(): Boolean
    fun getPublicKeyByPath(path: String): PublicKey
}
