package io.horizontalsystems.bitcoincore.blocks

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.bitcoincore.Fixtures
import io.horizontalsystems.bitcoincore.blocks.validators.BlockValidatorException
import io.horizontalsystems.bitcoincore.blocks.validators.IBlockValidator
import io.horizontalsystems.bitcoincore.core.HashBytes
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.BlockHash
import io.horizontalsystems.bitcoincore.models.Checkpoint
import io.horizontalsystems.bitcoincore.models.InventoryItem
import io.horizontalsystems.bitcoincore.models.MerkleBlock
import io.horizontalsystems.bitcoincore.models.OrphanBlock
import io.horizontalsystems.bitcoincore.network.messages.GetDataMessage
import io.horizontalsystems.bitcoincore.network.messages.GetHeadersMessage
import io.horizontalsystems.bitcoincore.network.messages.HeadersMessage
import io.horizontalsystems.bitcoincore.network.messages.IMessage
import io.horizontalsystems.bitcoincore.network.messages.MerkleBlockMessage
import io.horizontalsystems.bitcoincore.network.peer.Peer
import io.horizontalsystems.bitcoincore.network.peer.PeerManager
import io.horizontalsystems.bitcoincore.network.peer.task.PeerTask
import io.horizontalsystems.bitcoincore.storage.BlockHeader
import io.horizontalsystems.bitcoincore.storage.CoreDatabase
import io.horizontalsystems.bitcoincore.storage.Storage
import io.horizontalsystems.bitcoincore.transactions.BlockTransactionProcessor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real download, syncer, chain and Room; only the peer is a fake that answers from [chain]. */
@RunWith(RobolectricTestRunner::class)
class AncestorRecoveryTest {

    private lateinit var database: CoreDatabase
    private lateinit var storage: Storage
    private lateinit var download: BlockDownload

    private val chain = (CHAIN_START..NEW_BLOCK).associateWith(::header)
    private val heights = chain.entries.associate { (height, header) -> HashBytes(header.hash) to height }
    private val transactionProcessor = mock<BlockTransactionProcessor>()
    private val walletTransaction = Fixtures.transactionP2PKH
    private var transactionHeight = 0
    private val peer = FakePeer()

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CoreDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storage = Storage(database)
        storage.saveBlock(Block(chain.getValue(STORED), STORED))
        // The tip comes from the API and knows no parent.
        storage.saveBlock(Block(chain.getValue(TIP), TIP).apply { previousBlockHash = byteArrayOf() })
        WAITING.forEach(::storeWaiting)
    }

    @After
    fun tearDown() {
        download.close()
        database.close()
    }

    @Test
    fun sync_checkpointAboveGap_downloadsEachMissingBlockOnce() {
        syncUntilConnected(checkpointHeight = 1_300)

        assertDownloadedBlocksAtMost(MISSING_BLOCKS + 3 * WAITING.count())
    }

    @Test
    fun sync_checkpointAboveGapAndQueuedBlocks_downloadsEachMissingBlockOnce() {
        syncUntilConnected(checkpointHeight = 1_300, queued = WAITING.toList())

        assertDownloadedBlocksAtMost(MISSING_BLOCKS + 6 * WAITING.count())
    }

    @Test
    fun sync_checkpointBelowGap_loadsHeadersUntilGapCloses() {
        syncUntilConnected(checkpointHeight = 1_000)

        assertDownloadedBlocksAtMost(3 * WAITING.count())
    }

    @Test
    fun sync_checkpointBelowGapAndQueuedBlocks_loadsHeadersUntilGapCloses() {
        syncUntilConnected(checkpointHeight = 1_000, queued = WAITING.toList())
    }

    @Test
    fun sync_waitingBlockHasWalletTransaction_processesItAfterRecovery() {
        transactionHeight = WAITING.last - 40

        syncUntilConnected(checkpointHeight = 1_300)

        assertTransactionProcessed()
    }

    @Test
    fun sync_parentOfWaitingBlockArrivesDuringRecovery_processesTransactionOfWaitingBlock() =
        assertTransactionProcessedWhenParentIsFoundBefore(STORED)

    @Test
    fun sync_parentOfWaitingBlockArrivesWithLastAncestor_processesTransactionOfWaitingBlock() =
        assertTransactionProcessedWhenParentIsFoundBefore(LAST_ANCESTOR + 1)

    @Test
    fun sync_waitingBlockIsFarInQueue_processesItsWalletTransaction() {
        transactionHeight = WAITING.last

        syncUntilConnected(checkpointHeight = 1_300, queued = WAITING.toList())

        assertTransactionProcessed()
    }

    @Test
    fun sync_newBlockIsAnnouncedDuringRecovery_downloadsIt() {
        peer.beforeBlock = { height ->
            if (height == LAST_ANCESTOR) {
                val announced = InventoryItem(InventoryItem.MSG_BLOCK, chain.getValue(NEW_BLOCK).hash)
                download.handleInventoryItems(peer.mock, listOf(announced))
            }
        }

        syncUntilConnected(checkpointHeight = 1_300)

        assertEquals(NEW_BLOCK, storage.getBlock(chain.getValue(NEW_BLOCK).hash)?.height)
    }

    private fun assertTransactionProcessedWhenParentIsFoundBefore(deliveredHeight: Int) {
        val parent = WAITING.last + 2
        transactionHeight = parent + 1
        storeWaiting(transactionHeight)
        peer.beforeBlock = { height ->
            // The API has found a wallet transaction in the parent.
            if (height == deliveredHeight) storage.addBlockHashes(listOf(BlockHash(chain.getValue(parent).hash, parent)))
        }

        syncUntilConnected(checkpointHeight = 1_300, queued = listOf(transactionHeight))

        assertTransactionProcessed()
    }

    private fun assertTransactionProcessed() {
        verify(transactionProcessor)
            .processReceived(eq(listOf(walletTransaction)), argThat { height == transactionHeight }, any())
    }

    private fun storeWaiting(height: Int) =
        storage.addOrphanBlock(OrphanBlock(MerkleBlock(chain.getValue(height), emptyMap())))

    private fun assertDownloadedBlocksAtMost(limit: Int) =
        assertTrue("${peer.sentBlocks} blocks downloaded, limit $limit", peer.sentBlocks <= limit)

    private fun syncUntilConnected(checkpointHeight: Int, queued: List<Int> = emptyList()) {
        download = download(checkpointHeight)
        download.onStart()
        storage.addBlockHashes(queued.mapIndexed { i, height -> BlockHash(chain.getValue(height).hash, 0, i + 1) })
        download.onPeerConnect(peer.mock)
        assertTrue(peer.answerNextRequest())

        while (storage.getOrphanBlocks().isNotEmpty() || peer.busy) {
            assertTrue("sync stopped, ${peer.sentBlocks} blocks downloaded", peer.answerNextRequest())
            assertTrue("sync goes in circles", peer.sentBlocks < 10_000)
        }
        assertEquals(WAITING.last, storage.getBlock(chain.getValue(WAITING.last).hash)?.height)
    }

    private fun download(checkpointHeight: Int): BlockDownload {
        val checkpoint = mock<Checkpoint> {
            on { block } doReturn Block(chain.getValue(checkpointHeight), checkpointHeight)
            on { additionalBlocks } doReturn emptyList()
        }
        val extractor = mock<MerkleBlockExtractor>()
        whenever(extractor.extract(any())).thenAnswer { merkleBlock(it.getArgument<MerkleBlockMessage>(0).header) }
        val syncer = BlockSyncer(
            storage,
            Blockchain(storage, RetargetValidator(), mock(), "test"),
            transactionProcessor,
            mock(),
            checkpoint,
            headerWalkEnabled = true
        )
        val peerManager = PeerManager().apply { add(peer.mock) }
        return BlockDownload(syncer, peerManager, extractor, mock(), requestUnknownBlocks = true, logTag = "TEST")
    }

    private fun merkleBlock(header: BlockHeader): MerkleBlock {
        if (heights[HashBytes(header.hash)] != transactionHeight) return MerkleBlock(header, emptyMap())

        return MerkleBlock(header, mapOf(HashBytes(walletTransaction.header.hash) to true))
            .apply { associatedTransactions.add(walletTransaction) }
    }

    private inner class FakePeer : PeerTask.Requester, PeerTask.Listener {
        private val tasks = CopyOnWriteArrayList<PeerTask>()
        private val requests = LinkedBlockingQueue<IMessage>()
        var sentBlocks = 0
            private set
        val busy get() = tasks.isNotEmpty()
        var beforeBlock: (Int) -> Unit = {}

        override val protocolVersion = 1

        val mock = mock<Peer> {
            on { host } doReturn "1.2.3.4"
            on { connected } doReturn true
            on { announcedLastBlockHeight } doReturn TIP
            on { ready } doAnswer { tasks.isEmpty() }
            on { addTask(any()) } doAnswer { addTask(it.getArgument(0)) }
        }

        private fun addTask(task: PeerTask) {
            tasks.add(task)
            task.listener = this
            task.requester = this
            task.start()
        }

        override fun send(message: IMessage) = requests.put(message)

        /** False when the kit has nothing more to ask. */
        fun answerNextRequest(): Boolean {
            when (val request = requests.poll(3, TimeUnit.SECONDS)) {
                is GetDataMessage -> request.inventory.forEach { item ->
                    sentBlocks++
                    val height = heights.getValue(HashBytes(item.hash))
                    beforeBlock(height)
                    receive(MerkleBlockMessage(chain.getValue(height), 1, 0, emptyList(), 0, byteArrayOf()))
                }

                is GetHeadersMessage -> receive(HeadersMessage(headersAfter(request.hashes)))
                null -> return false
                else -> error("Unexpected request $request")
            }
            return true
        }

        private fun receive(message: IMessage) {
            tasks.firstOrNull { it.handleMessage(message) }
        }

        private fun headersAfter(locator: List<ByteArray>): Array<BlockHeader> {
            val known = locator.firstNotNullOf { heights[HashBytes(it)] }
            return (known + 1..minOf(known + HEADERS_PER_REPLY, TIP)).map(chain::getValue).toTypedArray()
        }

        override fun onTaskCompleted(task: PeerTask) {
            tasks.remove(task)
            download.handleCompletedTask(mock, task)
            if (tasks.isEmpty()) download.onPeerReady(mock)
        }

        override fun onTaskFailed(task: PeerTask, e: Exception) = throw e
    }

    private inner class RetargetValidator : IBlockValidator {
        override fun validate(block: Block, previousBlock: Block) {
            if (block.height % INTERVAL != 0) return
            val needed = block.height - INTERVAL - 1
            storage.getBlock(needed) ?: throw BlockValidatorException.NoCheckpointBlock(needed)
        }
    }

    private fun header(height: Int) = BlockHeader(
        version = 1,
        previousBlockHeaderHash = hash("${height - 1}"),
        merkleRoot = hash("root$height"),
        timestamp = height.toLong(),
        bits = 1,
        nonce = 0,
        hash = hash("$height")
    )

    private fun hash(seed: String) = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())

    private companion object {
        const val INTERVAL = 100
        const val CHAIN_START = 999
        const val STORED = 1_180
        const val RETARGET = 1_200
        const val TIP = 1_400
        const val NEW_BLOCK = TIP + 1
        const val HEADERS_PER_REPLY = 50
        const val LAST_ANCESTOR = RETARGET - INTERVAL - 1
        const val MISSING_BLOCKS = STORED - LAST_ANCESTOR
        val WAITING = STORED + 1..1_290
    }
}
