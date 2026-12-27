package io.horizontalsystems.bitcoincore.blocks

import io.horizontalsystems.bitcoincore.core.IBlockSyncListener
import io.horizontalsystems.bitcoincore.core.IInitialDownload
import io.horizontalsystems.bitcoincore.extensions.toHexString
import io.horizontalsystems.bitcoincore.models.BlockHash
import io.horizontalsystems.bitcoincore.models.InventoryItem
import io.horizontalsystems.bitcoincore.models.MerkleBlock
import io.horizontalsystems.bitcoincore.network.peer.Peer
import io.horizontalsystems.bitcoincore.network.peer.PeerManager
import io.horizontalsystems.bitcoincore.network.peer.PeerScopedExecutor
import io.horizontalsystems.bitcoincore.network.peer.task.GetBlockHashesTask
import io.horizontalsystems.bitcoincore.network.peer.task.GetBlockHeadersTask
import io.horizontalsystems.bitcoincore.network.peer.task.GetMerkleBlocksTask
import io.horizontalsystems.bitcoincore.network.peer.task.PeerTask
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlin.math.max

class BlockDownload(
    private var blockSyncer: BlockSyncer,
    private val peerManager: PeerManager,
    private val merkleBlockExtractor: MerkleBlockExtractor,
    private val blockMessageExtractor: BlockMessageExtractor,
    private val requestUnknownBlocks: Boolean,
    private val logTag: String
) : IInitialDownload, GetMerkleBlocksTask.MerkleBlockHandler, AutoCloseable {

    override var listener: IBlockSyncListener? = null
    override val syncedPeers = CopyOnWriteArrayList<Peer>()
    private val peerSyncListeners = CopyOnWriteArrayList<IPeerSyncListener>()
    private val peerSwitchMinimumRatio = 1.5

    @Volatile
    override var syncPeer: Peer? = null
    @Volatile
    private var selectNewPeer = false
    @Volatile
    private var headerTaskPending = false
    private val peersQueue = PeerScopedExecutor()
    private val logger = Logger.getLogger("BlockDownload")

    private class PeerSyncState(@Volatile var synced: Boolean = false, @Volatile var blockHashesSynced: Boolean = false)
    private val peerSyncStates = ConcurrentHashMap<String, PeerSyncState>()

    private fun getPeerSyncState(peer: Peer): PeerSyncState {
        return peerSyncStates.getOrPut(peer.host) { PeerSyncState() }
    }

    private var minMerkleBlocks = 500.0
    private var minTransactions = 50_000.0
    private var minReceiveBytes = 100_000.0
    private var slowPeersDisconnected = 0

    override fun addPeerSyncListener(peerSyncListener: IPeerSyncListener) {
        peerSyncListeners.add(peerSyncListener)
    }

    override fun handleInventoryItems(peer: Peer, inventoryItems: List<InventoryItem>) {
        val state = getPeerSyncState(peer)
        val acceptsNewBlocks = state.synced || blockSyncer.recoveringAncestors
        if (acceptsNewBlocks && inventoryItems.any { it.type == InventoryItem.MSG_BLOCK }) {
            markNotSynced(peer)
            state.blockHashesSynced = false
            peer.blockHashesSynced = false
            if (requestUnknownBlocks) {
                blockSyncer.addBlockHashes(inventoryItems.filter { it.type == InventoryItem.MSG_BLOCK }
                    .map { it.hash })
            }

            assignNextSyncPeer()
        }
    }

    override fun handleCompletedTask(peer: Peer, task: PeerTask): Boolean {
        if (task.owner != null && task.owner !== this) return false

        return when (task) {
            is GetBlockHashesTask -> {
                if (task.blockHashes.isEmpty()) {
                    markBlockHashesSynced(peer)
                } else {
                    blockSyncer.addBlockHashes(task.blockHashes)
                }
                true
            }

            is GetBlockHeadersTask -> {
                headerTaskPending = false
                handleAncestorHeaders(peer, task)
                true
            }

            is GetMerkleBlocksTask -> {
                blockSyncer.downloadIterationCompleted()
                true
            }

            else -> false
        }
    }

    override fun handleMerkleBlock(merkleBlock: MerkleBlock) {
        val maxBlockHeight = syncPeer?.announcedLastBlockHeight ?: 0
        blockSyncer.handleMerkleBlock(merkleBlock, maxBlockHeight)
    }

    override fun onStart() {
        peersQueue.start()
        headerTaskPending = false
        blockSyncer.prepareForDownload()
    }

    override fun onStop() {
        peersQueue.close()
    }

    /**
     * Explicit teardown invoked from BitcoinCore.stop(). Idempotent with
     * onStop(); required for the SharedPeerGroup case where onStop() may
     * never fire (refcount > 0 — other shared kits are still running).
     */
    override fun close() {
        peersQueue.close()
    }

    override fun onRefresh() {
        if (syncPeer == null) {
            peerManager.connected().forEach { peer ->
                getPeerSyncState(peer).synced = false
                peer.synced = false
            }

            assignNextSyncPeer()
        }
    }

    override fun onPeerCreate(peer: Peer) {
        peer.localBestBlockHeight = blockSyncer.localDownloadedBestBlockHeight
    }

    override fun onPeerConnect(peer: Peer) {
        syncPeer?.let {
            if (it.connectionTime > peer.connectionTime * peerSwitchMinimumRatio) {
                selectNewPeer = true
            }
        }
        assignNextSyncPeer()
    }

    override fun onPeerReady(peer: Peer) {
        if (peer == syncPeer) {
            downloadBlockchain()
        } else if (syncPeer == null && blockSyncer.recoveringAncestors) {
            // The gap showed up in blocks that arrived after the peer was marked synced
            markNotSynced(peer)
            assignNextSyncPeer()
        }
    }

    override fun onPeerDisconnect(peer: Peer, e: Exception?) {
        if (e is GetMerkleBlocksTask.PeerTooSlow) {
            slowPeersDisconnected += 1

            if (slowPeersDisconnected >= 3) {
                slowPeersDisconnected = 0
                minMerkleBlocks /= 3
                minTransactions /= 3
                minReceiveBytes /= 3
            }
        }

        peerSyncStates.remove(peer.host)
        syncedPeers.remove(peer)

        if (peer == syncPeer) {
            syncPeer = null
            headerTaskPending = false
            blockSyncer.downloadFailed()
            assignNextSyncPeer()
        }
    }

    private fun assignNextSyncPeer() {
        peersQueue.execute {
            if (syncPeer == null) {
                val notSyncedPeers = peerManager.sorted().filter { !getPeerSyncState(it).synced }
                if (notSyncedPeers.isEmpty()) {
                    peerSyncListeners.forEach { it.onAllPeersSynced() }
                }

                notSyncedPeers.firstOrNull { it.ready }?.let { nonSyncedPeer ->
                    syncPeer = nonSyncedPeer
                    blockSyncer.downloadStarted()

                    logger.info("$logTag: Start syncing peer ${nonSyncedPeer.host}")

                    downloadBlockchain()
                }
            }
        }
    }

    private fun downloadBlockchain() {
        syncPeer?.let { peer ->
            if (!peer.ready) return

            if (selectNewPeer) {
                selectNewPeer = false
                blockSyncer.downloadCompleted()
                syncPeer = null
                assignNextSyncPeer()
                return
            }

            val state = getPeerSyncState(peer)

            // Need to request all blocks to resolve orphaned blocks
            (blockSyncer.getOrphanParents()).let {
                if (!it.isEmpty()) {
                    logger.info("$logTag: Requesting orphan parents (${it.size} [${it[0].headerHash.toHexString()}, ...]")
                    requestMerkleBlocks(peer, it)
                }
            }

            val blockHashes = blockSyncer.getBlockHashes(limit = 50)
            if (blockHashes.isNotEmpty()) {
                requestMerkleBlocks(peer, blockHashes)
            }
            val blockHashesSynced = syncBlockHashesIfNeeded(peer, state)
            val headersRequested = requestAncestorHeaders(peer)
            if (blockHashes.isEmpty()) {
                state.synced = blockHashesSynced && !headersRequested
                peer.synced = state.synced
            }

            if (state.synced) {

                syncedPeers.add(peer)

                blockSyncer.downloadCompleted()
                peer.sendMempoolMessage()
                logger.info("$logTag: Peer synced ${peer.host}")
                syncPeer = null
                assignNextSyncPeer()
                peerSyncListeners.forEach { it.onPeerSynced(peer) }

                listener?.onBlockSyncFinished()
            }
        }
    }

    private fun syncBlockHashesIfNeeded(peer: Peer, state: PeerSyncState): Boolean {
        if (!requestUnknownBlocks || state.blockHashesSynced) return true

        val expectedHashesMinCount = max(peer.announcedLastBlockHeight - blockSyncer.localKnownBestBlockHeight, 0)
        if (expectedHashesMinCount == 0) {
            markBlockHashesSynced(peer)
            return true
        }

        val task = GetBlockHashesTask(
            blockSyncer.getBlockLocatorHashes(peer.announcedLastBlockHeight),
            expectedHashesMinCount
        )
        task.owner = this
        peer.addTask(task)
        return false
    }

    private fun markNotSynced(peer: Peer) {
        getPeerSyncState(peer).synced = false
        peer.synced = false
        syncedPeers.remove(peer)
    }

    private fun markBlockHashesSynced(peer: Peer) {
        getPeerSyncState(peer).blockHashesSynced = true
        peer.blockHashesSynced = true
    }

    private fun requestMerkleBlocks(peer: Peer, hashes: List<BlockHash>) {
        val task = GetMerkleBlocksTask(
            hashes = hashes,
            merkleBlockHandler = this,
            merkleBlockExtractor = merkleBlockExtractor,
            blockMessageExtractor = blockMessageExtractor,
            minMerkleBlocks = minMerkleBlocks,
            minTransactions = minTransactions,
            minReceiveBytes = minReceiveBytes,
            logTag = logTag
        )
        task.owner = this
        peer.addTask(task)
    }

    private fun requestAncestorHeaders(peer: Peer): Boolean {
        if (headerTaskPending) return false

        val locator = blockSyncer.pendingHeaderLocator() ?: return false
        val task = GetBlockHeadersTask(locator)
        task.owner = this
        headerTaskPending = true
        peer.addTask(task)
        return true
    }

    /**
     * Peer.onTaskCompleted removes the task before dispatching, so an exception escaping here
     * would skip onReady and leave the peer selected with nothing left to time out.
     */
    private fun handleAncestorHeaders(peer: Peer, task: GetBlockHeadersTask) {
        try {
            blockSyncer.handleBlockHeaders(task.blockHeaders)
        } catch (e: Exception) {
            logger.warning("$logTag: Failed to store recovered ancestors: ${e.message}")
            peer.close(e)
        }
    }
}
