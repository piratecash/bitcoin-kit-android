package io.horizontalsystems.bitcoincore.apisync.blockchair

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.bitcoincore.RxTestRule
import io.horizontalsystems.bitcoincore.apisync.BiApiTransactionProvider
import io.horizontalsystems.bitcoincore.apisync.model.AddressItem
import io.horizontalsystems.bitcoincore.apisync.model.TransactionItem
import io.horizontalsystems.bitcoincore.blocks.Blockchain
import io.horizontalsystems.bitcoincore.blocks.IBlockchainDataListener
import io.horizontalsystems.bitcoincore.core.IApiSyncerListener
import io.horizontalsystems.bitcoincore.core.IApiTransactionProvider
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.PluginManager
import io.horizontalsystems.bitcoincore.core.Wallet
import io.horizontalsystems.bitcoincore.extensions.toHexString
import io.horizontalsystems.bitcoincore.extensions.toReversedByteArray
import io.horizontalsystems.bitcoincore.managers.ApiManager
import io.horizontalsystems.bitcoincore.managers.ApiSyncStateManager
import io.horizontalsystems.bitcoincore.managers.Bip44RestoreKeyConverter
import io.horizontalsystems.bitcoincore.managers.IIrregularOutputFinder
import io.horizontalsystems.bitcoincore.managers.PublicKeyManager
import io.horizontalsystems.bitcoincore.managers.RestoreKeyConverterChain
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.BlockHash
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.models.TransactionMetadata
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.BlockHeader
import io.horizontalsystems.bitcoincore.storage.CoreDatabase
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import io.horizontalsystems.bitcoincore.storage.Storage
import io.horizontalsystems.bitcoincore.transactions.AddressExtractor
import io.horizontalsystems.bitcoincore.transactions.BlockTransactionProcessor
import io.horizontalsystems.bitcoincore.transactions.TransactionConflictsResolver
import io.horizontalsystems.bitcoincore.transactions.extractors.MyOutputsCache
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionExtractor
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionMetadataExtractor
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionOutputProvider
import io.horizontalsystems.bitcoincore.transactions.fullTransaction
import io.horizontalsystems.bitcoincore.transactions.payTo
import io.horizontalsystems.bitcoincore.utils.Base58AddressConverter
import io.horizontalsystems.hdwalletkit.HDWallet
import io.reactivex.schedulers.TestScheduler
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.gt
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.robolectric.RobolectricTestRunner

/** Real syncer, block processor and Room; only the server and the peer are fakes. */
@RunWith(RobolectricTestRunner::class)
class BlockchairApiSyncerRepairTest {

    private val hdWallet = Wallet(
        HDWallet(ByteArray(32).also { SecureRandom().nextBytes(it) }, 0, HDWallet.Purpose.BIP44),
        GAP_LIMIT
    )
    private val addressConverter = Base58AddressConverter(0, 5)
    private val restoreKeyConverter = RestoreKeyConverterChain().apply { add(Bip44RestoreKeyConverter(addressConverter)) }
    private val serializer = BaseTransactionSerializer()
    private val server = MockWebServer()
    private val chain = FakeChain()
    private val wallets = mutableListOf<TestWallet>()

    @Before
    fun setup() {
        RxTestRule.setup()
        server.dispatcher = chain
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        wallets.forEach { it.database.close() }
    }

    @Test
    fun sync_restoreClosedInRoundTwo_nextLaunchFindsAllTransactions() {
        val wallet = TestWallet()
        wallet.sync(closeAtAddressRequest = 2)
        assertEquals(KNOWN_TO_ROUND_ONE, wallet.queued())

        wallet.sync()

        assertEquals(chain.names(), wallet.queued())
    }

    @Test
    fun sync_walletWithLostHistory_downloadsOnlyLostBlocksAndEqualsCleanRestore() {
        assertRepairedWalletEqualsCleanRestore(TestWallet().apply { loseHistory() })
    }

    @Test
    fun sync_lostHistoryAndLinksSavedWithoutAmounts_equalsCleanRestore() {
        val wallet = TestWallet().apply {
            loseHistory()
            deliverKnownAgainAsOldVersion()
        }

        assertRepairedWalletEqualsCleanRestore(wallet)
    }

    private fun assertRepairedWalletEqualsCleanRestore(damaged: TestWallet) {
        val clean = restoredWallet()
        assertNotEquals(clean.state(), damaged.state())

        damaged.sync()
        assertEquals(listOf("B", "G"), damaged.queued())
        damaged.download()

        assertEquals(clean.state(), damaged.state())

        damaged.sync()
        assertEquals(emptyList<String>(), damaged.queued())
    }

    @Test
    fun sync_healthyWalletAfterUpdate_costsOneRegularSyncAndChangesNothing() {
        val wallet = restoredWallet()
        wallet.sync()
        assertEquals(LAST_HEIGHT, wallet.storage.pendingStopHeight)
        val regularRequests = chain.requests.toMap()
        val before = wallet.state()
        wallet.markForCheck()

        wallet.sync()

        assertEquals(LAST_HEIGHT, wallet.storage.pendingStopHeight)
        assertEquals(emptyList<String>(), wallet.queued())
        assertEquals(regularRequests, chain.requests)
        assertEquals(setOf("addresses", "stats"), chain.requests.keys)
        assertEquals(before, wallet.state())
        verifyNoInteractions(wallet.dataListener, wallet.addressExtractor)
        verify(wallet.syncListener, never()).onTransactionsFound(gt(0))
        verify(wallet.syncListener).onSyncSuccess()
    }

    @Test
    fun sync_repairClosedBeforeQueueIsWritten_nextSyncFinishesIt() {
        val wallet = TestWallet().apply { loseHistory() }
        wallet.sync(closeAtAddressRequest = 1)
        assertEquals(emptyList<String>(), wallet.queued())

        assertRepairedWalletEqualsCleanRestore(wallet)
    }

    @Test
    fun sync_repairQueuedButStatisticsFail_nextSyncFinishesItWithoutStoredBlocks() {
        val wallet = TestWallet().apply { loseHistory() }
        chain.failing = "stats"
        wallet.sync()
        verify(wallet.syncListener, never()).onSyncSuccess()
        assertEquals(0, wallet.storage.pendingStopHeight)
        wallet.download()

        chain.failing = null
        wallet.sync()

        verify(wallet.syncListener).onSyncSuccess()
        assertEquals(LAST_HEIGHT, wallet.storage.pendingStopHeight)
        assertEquals(emptyList<String>(), wallet.queued())
        assertEquals(restoredWallet().state(), wallet.state())
    }

    @Test
    fun sync_newTransactionAndStatisticsFailOnce_onlyItIsQueued() {
        val wallet = restoredWallet()
        wallet.sync()
        chain.add(Tx("N", 900_100, listOf(FOREIGN to 7), listOf(external(3) to 900L)))
        chain.failing = "stats"

        wallet.sync()
        verify(wallet.syncListener, never()).onSyncSuccess()
        assertEquals(LAST_HEIGHT, wallet.storage.pendingStopHeight)
        chain.failing = null
        wallet.retryScheduler.advanceTimeBy(1, TimeUnit.MINUTES)

        assertEquals(listOf("N"), wallet.queued())
        assertEquals(900_100, wallet.storage.pendingStopHeight)
        verify(wallet.syncListener).onSyncSuccess()
    }

    @Test
    fun sync_incrementalScanClosedAfterRoundOne_nextLaunchFindsHistoryOfLaterKeys() {
        val wallet = restoredWallet()
        wallet.sync()
        // M is older than N, but its key exists only after N is found.
        chain.add(Tx("N", 900_200, listOf(FOREIGN to 7), listOf(external(44) to 900L)))
        chain.add(Tx("M", 900_150, listOf(FOREIGN to 8), listOf(external(60) to 800L)))
        wallet.sync(closeAtAddressRequest = chain.requests.getValue("addresses") + 1)
        assertEquals(listOf("N"), wallet.queued())

        wallet.sync()

        assertEquals(listOf("M", "N"), wallet.queued())
    }

    @Test
    fun sync_paymentConfirmedBetweenSyncs_findsEarlierDepositNobodyAnnounced() {
        val wallet = restoredWallet()
        chain.add(Tx("N", 900_200, listOf(FOREIGN to 7), listOf(external(3) to 900L)))
        chain.add(Tx("P", 900_300, listOf("E" to 0), listOf(null to 90L)))
        // The check of pending transactions queues only the block of the payment.
        wallet.storage.addBlockHashes(listOf(BlockHash(blockHashOf(900_300).toReversedByteArray(), 900_300)))
        wallet.download()

        wallet.sync()

        assertEquals(listOf("N"), wallet.queued())
    }

    @Test
    fun sync_storedTransactionMovedToNextBlock_isQueued() {
        val wallet = restoredWallet()
        wallet.sync()
        chain.moveToNextBlock("D")

        wallet.sync()

        assertEquals(listOf("D"), wallet.queued())
    }

    @Test
    fun sync_blockRemovedByReorganization_transactionIsQueuedAgain() {
        val wallet = restoredWallet()
        wallet.sync()
        wallet.storage.deleteBlocks(listOf(wallet.blockOf("D")))

        wallet.sync()

        assertEquals(listOf("D"), wallet.queued())
    }

    @Test
    fun sync_scanAfterReorganizationClosedAfterRoundOne_nextLaunchFindsHistoryOfLaterKeys() {
        val wallet = restoredWallet()
        wallet.sync()
        wallet.storage.deleteBlocks(listOf(wallet.blockOf("D")))
        chain.add(Tx("N", 900_071, listOf(FOREIGN to 7), listOf(external(44) to 900L)))
        chain.add(Tx("M", 900_069, listOf(FOREIGN to 8), listOf(external(60) to 800L)))
        wallet.sync(closeAtAddressRequest = chain.requests.getValue("addresses") + 1)
        assertEquals(listOf("D", "N"), wallet.queued())

        wallet.sync()

        assertEquals(listOf("M", "D", "N"), wallet.queued())
    }

    @Test
    fun sync_storedInStaleBlock_isQueued() {
        val wallet = restoredWallet()
        wallet.storage.updateBlock(wallet.blockOf("D").apply { stale = true })
        wallet.markForCheck()

        wallet.sync()

        assertEquals(listOf("D"), wallet.queued())
    }

    @Test
    fun sync_storedAsUnconfirmed_isQueued() {
        val wallet = restoredWallet()
        wallet.storage.updateTransaction(requireNotNull(wallet.storage.getTransaction(hashOf("D"))).apply { blockHash = null })
        wallet.markForCheck()

        wallet.sync()

        assertEquals(listOf("D"), wallet.queued())
    }

    @Test
    fun sync_serverAnswersIncompletely_failsAndNextSyncFindsEverything() {
        listOf<FakeChain.() -> Unit>(
            { blockWithoutHash = 900_050 },
            { notFoundAsHtml = "addresses" },
            { notFoundAsHtml = "blocks" }
        ).forEach { breakServer ->
            val wallet = TestWallet()
            chain.breakServer()
            wallet.sync()
            verify(wallet.syncListener, never()).onSyncSuccess()

            chain.repair()
            wallet.sync()

            verify(wallet.syncListener).onSyncSuccess()
            assertEquals(chain.names(), wallet.queued())
        }
    }

    @Test
    fun sync_unusedWallet_completesWithEmptyHistory() {
        chain.clear()
        val wallet = TestWallet()

        wallet.sync()

        verify(wallet.syncListener).onSyncSuccess()
        assertEquals(emptyList<String>(), wallet.queued())
    }

    @Test
    fun sync_itemsWithoutTransactionHash_areAllQueued() {
        val wallet = restoredWallet().apply { markForCheck() }

        wallet.sync { biApi(it, itemOf("A", withHash = false), itemOf("Y", withHash = false)) }

        assertEquals(listOf("A", "Y"), wallet.queued())
    }

    @Test
    fun sync_itemsWithTransactionHashThroughBiApi_storedAreNotQueued() {
        val wallet = TestWallet().apply { loseHistory() }

        wallet.sync { biApi(it, itemOf("A", withHash = true), itemOf("B", withHash = true)) }

        assertEquals(listOf("B"), wallet.queued())
    }

    private fun biApi(state: ApiSyncStateManager, vararg items: TransactionItem): IApiTransactionProvider {
        val provider = object : IApiTransactionProvider {
            override fun transactions(addresses: List<String>, stopHeight: Int?) =
                items.filter { item -> item.addressItems.any { it.address in addresses } }
        }
        return BiApiTransactionProvider(provider, provider, state)
    }

    private fun itemOf(name: String, withHash: Boolean): TransactionItem {
        val tx = chain.transaction(name)
        return TransactionItem(
            blockHash = blockHashOf(tx.height),
            blockHeight = tx.height,
            addressItems = chain.addressesOf(tx).map { AddressItem("", it) }.toMutableList(),
            txHash = tx.apiHash.takeIf { withHash }
        )
    }

    private fun restoredWallet() = TestWallet().apply {
        sync()
        download()
    }

    private fun external(index: Int) = hdWallet.publicKey(0, index, true)
    private fun change(index: Int) = hdWallet.publicKey(0, index, false)
    private fun addressOf(key: PublicKey) = restoreKeyConverter.keysForApiRestore(key).single()

    private fun hashOf(name: String) = chain.find(name)?.hash ?: ByteArray(32) { (name.single().code + it).toByte() }
    private fun blockHashOf(height: Int) = height.toString(16).padStart(64, '0')

    /** An output without a key goes to somebody else. */
    private inner class Tx(
        val name: String,
        val height: Int,
        val spent: List<Pair<String, Int>>,
        val outputs: List<Pair<PublicKey?, Long>>
    ) {
        val hash: ByteArray by lazy { toFullTransaction().header.hash }
        val apiHash get() = hash.reversedArray().toHexString()

        fun toFullTransaction() = fullTransaction(
            spent.map { (parent, index) -> hashOf(parent) to index.toLong() },
            outputs.map { (key, value) -> payTo(key) to value }
        )
    }

    private inner class FakeChain : Dispatcher() {
        // The first round knows keys 0..19. B and G are found in round two, the change of C belongs to a
        // key derived only after G, and D spends that change.
        private val transactions = mutableListOf(
            Tx("A", 900_010, listOf(FOREIGN to 0), listOf(external(0) to 10_000L)),
            Tx("Y", 900_020, listOf(FOREIGN to 1), listOf(external(1) to 7_000L)),
            Tx("Z", 900_025, listOf(FOREIGN to 2), listOf(external(2) to 3_000L)),
            Tx("E", 900_030, listOf(FOREIGN to 3), listOf(external(10) to 100L)),
            Tx("J", 900_035, listOf("Z" to 0), listOf(change(28) to 2_500L)),
            Tx("F", 900_040, listOf(FOREIGN to 4), listOf(change(10) to 200L)),
            Tx("B", 900_050, listOf(FOREIGN to 5), listOf(external(25) to 4_000L)),
            Tx("G", 900_055, listOf(FOREIGN to 6), listOf(change(25) to 50L)),
            Tx("C", 900_060, listOf("A" to 0, "B" to 0), listOf(change(35) to 13_500L)),
            Tx("D", LAST_HEIGHT, listOf("C" to 0, "Y" to 0), listOf(null to 20_000L)),
        )

        val requests = sortedMapOf<String, Int>()
        var onAddressRequest: (Int) -> Unit = {}
        var failing: String? = null
        var notFoundAsHtml: String? = null
        var blockWithoutHash: Int? = null

        fun names() = transactions.sortedBy { it.height }.map { it.name }
        fun transaction(name: String) = transactions.single { it.name == name }
        fun find(name: String) = transactions.find { it.name == name }
        fun atHeight(height: Int) = transactions.filter { it.height == height }
        fun add(transaction: Tx) = transactions.add(transaction)
        fun clear() = transactions.clear()
        fun moveToNextBlock(name: String) =
            transactions.replaceAll { if (it.name == name) Tx(name, it.height + 1, it.spent, it.outputs) else it }

        fun repair() {
            notFoundAsHtml = null
            blockWithoutHash = null
        }

        fun addressesOf(tx: Tx): List<String> {
            val received = tx.outputs.mapNotNull { it.first }
            val spent = tx.spent.mapNotNull { (parent, index) ->
                transactions.firstOrNull { it.name == parent }?.outputs?.get(index)?.first
            }
            return (received + spent).map(::addressOf)
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = requireNotNull(request.path).substringBefore("?")
            val kind = listOf("addresses", "blocks").firstOrNull { "/$it/" in path } ?: path.substringAfterLast("/")
            val count = requests.merge(kind, 1, Int::plus) ?: 1
            if (kind == "addresses") onAddressRequest(count)

            val asked = path.substringAfterLast("/").split(",")
            return when {
                // Not retried by ApiManager, so no real delay.
                kind == failing -> MockResponse().setResponseCode(400)
                kind == notFoundAsHtml -> MockResponse().setResponseCode(404).setBody("<html>404 Not Found</html>")
                kind == "addresses" -> addresses(asked)
                kind == "blocks" -> blocks(asked.map(String::toInt))
                kind == "stats" -> MockResponse().setBody(STATS)
                else -> error("Unexpected request $path")
            }
        }

        private fun addresses(asked: List<String>): MockResponse {
            val rows = transactions.sortedByDescending { it.height }
                .flatMap { tx -> addressesOf(tx).filter { it in asked }.map { tx to it } }
            if (rows.isEmpty()) return MockResponse().setResponseCode(404).setBody("""{"data":null,"context":{"code":404}}""")

            val addresses = rows.map { it.second }.distinct().joinToString(",") { """"$it":{"script_hex":""}""" }
            val transactions = rows.joinToString(",") { (tx, address) ->
                """{"hash":"${tx.apiHash}","block_id":${tx.height},"balance_change":1,"address":"$address"}"""
            }
            return MockResponse().setBody("""{"data":{"addresses":{$addresses},"transactions":[$transactions]}}""")
        }

        private fun blocks(heights: List<Int>): MockResponse {
            val blocks = heights.filter { it != blockWithoutHash }
                .joinToString(",") { """"$it":{"block":{"id":$it,"hash":"${blockHashOf(it)}"}}""" }
            return MockResponse().setBody("""{"data":{$blocks}}""")
        }
    }

    private inner class TestWallet {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CoreDatabase::class.java)
            .setTransactionExecutor(Executors.newSingleThreadExecutor())
            .setQueryExecutor(Executors.newSingleThreadExecutor())
            .allowMainThreadQueries()
            .build()
        val storage = Storage(database).apply { setTransactionSerializer(serializer) }

        lateinit var syncListener: IApiSyncerListener
        lateinit var dataListener: IBlockchainDataListener
        lateinit var addressExtractor: AddressExtractor
        lateinit var retryScheduler: TestScheduler
        private lateinit var keyManager: PublicKeyManager
        private lateinit var processor: BlockTransactionProcessor

        init {
            wallets += this
        }

        /** Every sync builds new objects over the same database, as a new launch of the app does. */
        fun sync(
            closeAtAddressRequest: Int? = null,
            provider: (ApiSyncStateManager) -> IApiTransactionProvider = { blockchairProvider() }
        ) {
            launch()
            val stateManager = ApiSyncStateManager(storage, true)
            val syncer = BlockchairApiSyncer(
                storage, restoreKeyConverter, provider(stateManager), BlockchairLastBlockProvider(api()), keyManager,
                mock<Blockchain>(), stateManager, processor, retryScheduler
            )
            syncer.listener = syncListener
            chain.requests.clear()
            chain.onAddressRequest = { if (it == closeAtAddressRequest) syncer.terminate() }
            syncer.sync()
        }

        private fun launch() {
            syncListener = mock()
            dataListener = mock()
            addressExtractor = mock()
            retryScheduler = TestScheduler()
            keyManager = PublicKeyManager.create(storage, hdWallet, restoreKeyConverter)
            val metadataExtractor = TransactionMetadataExtractor(MyOutputsCache.create(storage), TransactionOutputProvider(storage))
            processor = BlockTransactionProcessor(
                storage,
                TransactionExtractor(addressConverter, storage, PluginManager(), metadataExtractor, addressExtractor),
                mock<IPublicKeyManager>(),
                mock<IIrregularOutputFinder>(),
                dataListener,
                TransactionConflictsResolver(storage),
                mock()
            )
        }

        private fun api() = BlockchairApi("bitcoin", null, ApiManager(server.url("").toString().trimEnd('/')))

        private fun blockchairProvider(): IApiTransactionProvider {
            val api = api()
            return BlockchairTransactionProvider(api, BlockchairBlockHashFetcher(api))
        }

        fun blockOf(name: String): Block {
            val blockHash = requireNotNull(storage.getTransaction(hashOf(name))?.blockHash)
            return requireNotNull(storage.getBlock(blockHash))
        }

        fun queued(): List<String> = blockHashes().sortedBy { it.height }.flatMap { chain.atHeight(it.height) }.map { it.name }

        private fun blockHashes(): List<BlockHash> = storage.getBlockHashesSortedBySequenceAndHeight(1000)

        fun download() {
            blockHashes().forEach { blockHash ->
                assertArrayEquals(blockHashOf(blockHash.height).toReversedByteArray(), blockHash.headerHash)
                // A peer sends only what is in the Bloom filter, and a known old spend is not.
                deliver(blockHash.headerHash, blockHash.height) { storage.getTransaction(hashOf(it.name)) == null }
                storage.deleteBlockHash(blockHash.headerHash)
            }
            keyManager.fillGap()
        }

        private fun deliver(headerHash: ByteArray, height: Int, isSent: (Tx) -> Boolean) {
            val block = storage.getBlock(headerHash)
                ?: Block(BlockHeader(1, byteArrayOf(), byteArrayOf(), height.toLong(), 1, 1, headerHash), height).also(storage::addBlock)
            processor.processReceived(chain.atHeight(height).filter(isSent).map { it.toFullTransaction() }, block, true)
        }

        /** What the old version left behind: round two never ran, yet the wallet is marked as restored. */
        fun loseHistory() {
            sync(closeAtAddressRequest = 2)
            download()
            storage.setInitialRestored(true)
            markForCheck()
        }

        /** The old version saved the links of a block delivered again, but not the amounts. */
        fun deliverKnownAgainAsOldVersion() {
            val stored = chain.names().mapNotNull { storage.getTransaction(hashOf(it)) }
            val metadata = database.transactionMetadata.getTransactionMetadata(stored.map { it.hash })
            chain.names().map(chain::transaction).filter { storage.getTransaction(hashOf(it.name)) != null }.forEach { tx ->
                val blockHash = requireNotNull(storage.getTransaction(hashOf(tx.name))?.blockHash)
                deliver(blockHash, tx.height) { true }
            }
            metadata.forEach(database.transactionMetadata::insert)
        }

        /** What the migration does to a restored wallet. */
        fun markForCheck() {
            storage.savePendingStopHeight(0)
        }

        fun state(): Map<String, List<Any?>> {
            val transactions = chain.names().associateWith { name ->
                storage.getTransaction(hashOf(name))?.let { header ->
                    val metadata = database.transactionMetadata.getTransactionMetadata(listOf(header.hash)).single()
                    listOf(
                        header.isMine, header.isOutgoing, metadata.type, metadata.amount, metadata.fee,
                        storage.getTransactionOutputs(header).map { listOf(it.publicKeyPath, it.changeOutput, it.scriptType, it.address) },
                        storage.getTransactionInputs(header).map { it.address }
                    )
                }.orEmpty()
            }
            return transactions + ("balance" to listOf(storage.getUnspentOutputs().sumOf { it.output.value }))
        }
    }

    private companion object {
        const val GAP_LIMIT = 20
        const val FOREIGN = "?"
        const val LAST_HEIGHT = 900_070
        const val STATS = """{"data":{"best_block_height":950000,"best_block_hash":"0e","best_block_time":"2026-12-26 00:00:00"}}"""
        val KNOWN_TO_ROUND_ONE = listOf("A", "Y", "Z", "E", "J", "F", "C", "D")
    }
}
