package io.horizontalsystems.bitcoincore.transactions

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.bitcoincore.BitcoinCore
import io.horizontalsystems.bitcoincore.BitcoinCore.SendType
import io.horizontalsystems.bitcoincore.Fixtures
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairApi
import io.horizontalsystems.bitcoincore.blocks.InitialBlockDownload
import io.horizontalsystems.bitcoincore.core.DataProvider
import io.horizontalsystems.bitcoincore.core.IConnectionManager
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.PluginManager
import io.horizontalsystems.bitcoincore.extensions.toReversedHex
import io.horizontalsystems.bitcoincore.managers.RestoreKeyConverterChain
import io.horizontalsystems.bitcoincore.managers.SyncManager
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.InvalidTransaction
import io.horizontalsystems.bitcoincore.models.SentTransaction
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.network.peer.Peer
import io.horizontalsystems.bitcoincore.network.peer.PeerManager
import io.horizontalsystems.bitcoincore.network.peer.task.SendTransactionTask
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.BlockHeader
import io.horizontalsystems.bitcoincore.storage.CoreDatabase
import io.horizontalsystems.bitcoincore.storage.Storage
import io.horizontalsystems.bitcoincore.transactions.TransactionBroadcastInfo.Stage
import io.horizontalsystems.bitcoincore.utils.AddressConverterChain
import io.horizontalsystems.bitcoincore.utils.PaymentAddressParser
import io.horizontalsystems.hdwalletkit.HDWallet.Purpose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
class TransactionBroadcastInfoTest {

    private lateinit var database: CoreDatabase
    private lateinit var storage: Storage
    private val peerManager = mock<PeerManager>()
    private val initialBlockDownload = mock<InitialBlockDownload>()
    private val transactionSyncer = mock<TransactionSyncer>()
    private val timer = mock<TransactionSendTimer>()
    private val readyPeer = mock<Peer> {
        on { ready } doReturn true
        on { host } doReturn "0.0.0.1"
    }

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CoreDatabase::class.java)
            .setTransactionExecutor(Executors.newSingleThreadExecutor())
            .setQueryExecutor(Executors.newSingleThreadExecutor())
            .allowMainThreadQueries()
            .build()
        storage = Storage(database).apply { setTransactionSerializer(BaseTransactionSerializer()) }
        whenever(transactionSyncer.getNewTransactions()).thenAnswer { storage.getNewTransactions() }
        givenNoPeers()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun transactionBroadcastInfo_malformedHash_notFound() {
        val transaction = insertTransaction(Transaction.Status.NEW)
        val core = bitcoinCore(sender(SendType.P2P))
        val hash = transaction.hash.toReversedHex()

        listOf("", "zz", hash.drop(1), "${hash}00", "0x${hash.drop(2)}", hash.replaceRange(0, 1, "g")).forEach { input ->
            assertEquals(input, Stage.NotFound, core.transactionBroadcastInfo(input).stage)
        }
    }

    @Test
    fun transactionBroadcastInfo_unknownHash_notFound() {
        val info = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo("ab".repeat(32))

        assertEquals(Stage.NotFound, info.stage)
        assertNull(info.hasBroadcastRecord)
    }

    @Test
    fun transactionBroadcastInfo_ownNewWithoutRow_pendingWithoutBroadcastRecord() {
        val transaction = insertTransaction(Transaction.Status.NEW)

        val info = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(Stage.Pending, info.stage)
        assertEquals(false, info.hasBroadcastRecord)
    }

    @Test
    fun transactionBroadcastInfo_ownNewWithRow_broadcastRecordSurvivesNewSender() {
        val transaction = insertTransaction(Transaction.Status.NEW)
        storage.addSentTransaction(SentTransaction(transaction.hash))

        val first = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo(transaction.hash.toReversedHex())
        val afterRestart = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(true, first.hasBroadcastRecord)
        assertEquals(true, afterRestart.hasBroadcastRecord)
    }

    @Test
    fun transactionBroadcastInfo_apiSendTypeWithRow_broadcastRecordUnknown() {
        val transaction = insertTransaction(Transaction.Status.NEW)
        storage.addSentTransaction(SentTransaction(transaction.hash))

        val info = bitcoinCore(sender(SendType.API(mock<BlockchairApi>()))).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(Stage.Pending, info.stage)
        assertNull(info.hasBroadcastRecord)
    }

    @Test
    fun transactionBroadcastInfo_relayed_inNetwork() {
        val transaction = insertTransaction(Transaction.Status.RELAYED)

        val info = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(Stage.InNetwork, info.stage)
        assertNull(info.hasBroadcastRecord)
    }

    @Test
    fun transactionBroadcastInfo_mined_confirmed() {
        val transaction = insertMinedTransaction()

        val info = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(Stage.Confirmed, info.stage)
    }

    @Test
    fun transactionBroadcastInfo_invalidTable_invalid() {
        val transaction = insertInvalidTransaction()

        val info = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(Stage.Invalid, info.stage)
        assertNull(info.hasBroadcastRecord)
    }

    @Test
    fun transactionBroadcastInfo_incomingWithRow_broadcastRecordUnknown() {
        val transaction = insertTransaction(Transaction.Status.NEW, isOutgoing = false)
        storage.addSentTransaction(SentTransaction(transaction.hash))

        val info = bitcoinCore(sender(SendType.P2P)).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(Stage.Pending, info.stage)
        assertNull(info.hasBroadcastRecord)
    }

    @Test
    fun transactionBroadcastInfo_noSender_stageWithoutSenderFacts() {
        val transaction = insertTransaction(Transaction.Status.NEW)
        storage.addSentTransaction(SentTransaction(transaction.hash))

        val info = bitcoinCore(sender = null).transactionBroadcastInfo(transaction.hash.toReversedHex())

        assertEquals(Stage.Pending, info.stage)
        assertNull(info.hasBroadcastRecord)
        assertNull(info.minPeers)
    }

    @Test
    fun transactionBroadcastInfo_peers_reportsConnectedReadyAndMinimum() {
        whenever(peerManager.connected()).thenReturn(listOf(readyPeer, mock(), mock()))
        whenever(peerManager.readyPears()).thenReturn(listOf(readyPeer, mock()))

        val info = bitcoinCore(sender(SendType.P2P, minConnectedPeerSize = 1)).transactionBroadcastInfo("ab".repeat(32))

        assertEquals(3, info.connectedPeers)
        assertEquals(2, info.readyPeers)
        assertEquals(1, info.minPeers)
    }

    @Test
    fun rebroadcastTransaction_relayedUnknownOrMalformed_nothingSent() = runBlocking {
        val relayed = insertTransaction(Transaction.Status.RELAYED).hash.toReversedHex()
        val core = bitcoinCore(sender(SendType.P2P))
        givenPeersAvailable()

        assertEquals(RebroadcastResult.InNetwork, core.rebroadcastTransaction(relayed))
        assertEquals(RebroadcastResult.NotPending, core.rebroadcastTransaction("ab".repeat(32)))
        assertEquals(RebroadcastResult.NotPending, core.rebroadcastTransaction("not a hash"))
        verify(readyPeer, never()).addTask(any())
    }

    @Test
    fun rebroadcastTransaction_mined_inNetwork() = runBlocking {
        val transaction = insertMinedTransaction()
        givenPeersAvailable()

        val result = bitcoinCore(sender(SendType.P2P)).rebroadcastTransaction(transaction.hash.toReversedHex())

        assertEquals(RebroadcastResult.InNetwork, result)
        verify(readyPeer, never()).addTask(any())
    }

    @Test
    fun rebroadcastTransaction_invalid_notPending() = runBlocking {
        val transaction = insertInvalidTransaction()
        givenPeersAvailable()

        val result = bitcoinCore(sender(SendType.P2P)).rebroadcastTransaction(transaction.hash.toReversedHex())

        assertEquals(RebroadcastResult.NotPending, result)
        verify(readyPeer, never()).addTask(any())
    }

    @Test
    fun rebroadcastTransaction_incomingNew_notPending() = runBlocking {
        val transaction = insertTransaction(Transaction.Status.NEW, isOutgoing = false)
        givenPeersAvailable()

        val result = bitcoinCore(sender(SendType.P2P)).rebroadcastTransaction(transaction.hash.toReversedHex())

        assertEquals(RebroadcastResult.NotPending, result)
        verify(readyPeer, never()).addTask(any())
    }

    @Test
    fun rebroadcastTransaction_noSender_notPending() = runBlocking {
        val transaction = insertTransaction(Transaction.Status.NEW)
        givenPeersAvailable()

        val result = bitcoinCore(sender = null).rebroadcastTransaction(transaction.hash.toReversedHex())

        assertEquals(RebroadcastResult.NotPending, result)
        verify(readyPeer, never()).addTask(any())
    }

    @Test
    fun rebroadcastTransaction_ownNewWithPeer_submittedAndRecorded() = runBlocking {
        val transaction = insertTransaction(Transaction.Status.NEW)
        val core = bitcoinCore(sender(SendType.P2P))
        givenPeersAvailable()

        val result = core.rebroadcastTransaction(transaction.hash.toReversedHex())

        assertEquals(RebroadcastResult.Submitted(1), result)
        verify(readyPeer).addTask(any<SendTransactionTask>())
        assertEquals(true, core.transactionBroadcastInfo(transaction.hash.toReversedHex()).hasBroadcastRecord)
    }

    @Test
    fun rebroadcastTransaction_replacedOriginal_notPendingAndNothingSent() = runBlocking {
        val transaction = insertTransaction(Transaction.Status.NEW, conflictingTxHash = ByteArray(32) { 1 })
        val core = bitcoinCore(sender(SendType.P2P))
        givenPeersAvailable()

        val result = core.rebroadcastTransaction(transaction.hash.toReversedHex())

        assertEquals(RebroadcastResult.NotPending, result)
        verify(readyPeer, never()).addTask(any<SendTransactionTask>())
    }

    @Test
    fun rebroadcastTransaction_ownNewNoPeers_noRecipientsAndExpiryStillDeletes() = runBlocking {
        val transaction = insertTransaction(Transaction.Status.NEW)

        val result = bitcoinCore(sender(SendType.P2P)).rebroadcastTransaction(transaction.hash.toReversedHex())

        assertEquals(RebroadcastResult.NoRecipients, result)
        verify(timer).startIfNotRunning()
        assertExpiryDeletes(transaction)
    }

    @Test
    fun sendPendingTransactions_ownNewNoPeers_expiryStillDeletes() {
        val transaction = insertTransaction(Transaction.Status.NEW)

        sender(SendType.P2P).sendPendingTransactions()

        verify(timer).startIfNotRunning()
        assertExpiryDeletes(transaction)
    }

    @Test
    fun stop_withSender_stopsRetryTimer() {
        val core = bitcoinCore(sender(SendType.P2P))

        core.stop()

        verify(timer).stop()
    }

    private fun assertExpiryDeletes(transaction: Transaction) {
        assertNull(storage.getSentTransaction(transaction.hash))
        val deleted = storage.deleteNewExpiredTransactions(listOf(transaction))
        assertEquals(listOf(transaction.hash.toReversedHex()), deleted.map { it.hash.toReversedHex() })
    }

    private fun insertTransaction(
        status: Int,
        isOutgoing: Boolean = true,
        blockHash: ByteArray? = null,
        conflictingTxHash: ByteArray? = null,
    ): Transaction {
        val header = Fixtures.transactionP2WPKH.header.apply {
            this.status = status
            this.isOutgoing = isOutgoing
            this.blockHash = blockHash
            this.conflictingTxHash = conflictingTxHash
            isMine = true
            timestamp = 100
        }
        database.transaction.insert(header)
        return header
    }

    private fun insertMinedTransaction(): Transaction {
        database.block.insert(Block(BlockHeader(1, byteArrayOf(), byteArrayOf(), 1, 1, 1, MINED_BLOCK), 1))
        return insertTransaction(Transaction.Status.RELAYED, blockHash = MINED_BLOCK)
    }

    private fun insertInvalidTransaction(): Transaction {
        val header = Fixtures.transactionP2WPKH.header.apply {
            isMine = true
            isOutgoing = true
        }
        val invalid = InvalidTransaction(header, "", null)
        database.invalidTransaction.insert(invalid)
        assertNotNull(storage.getInvalidTransaction(header.hash))
        assertNull(storage.getTransaction(header.hash))
        return invalid
    }

    private fun sender(sendType: SendType, minConnectedPeerSize: Int = 1) = TransactionSender(
        transactionSyncer,
        peerManager,
        initialBlockDownload,
        storage,
        timer,
        BaseTransactionSerializer(),
        sendType,
        allowBroadcastFromUnsyncedPeers = true,
        minConnectedPeerSize = minConnectedPeerSize,
        coroutineDispatcher = Dispatchers.Unconfined,
    )

    private fun bitcoinCore(sender: TransactionSender?) = BitcoinCore(
        storage = storage,
        dataProvider = mock<DataProvider>(),
        addressExtractor = mock<AddressExtractor>(),
        publicKeyManager = mock<IPublicKeyManager>(),
        addressConverter = mock<AddressConverterChain>(),
        restoreKeyConverterChain = mock<RestoreKeyConverterChain>(),
        transactionCreator = null,
        transactionFeeCalculator = null,
        replacementTransactionBuilder = null,
        paymentAddressParser = mock<PaymentAddressParser>(),
        syncManager = mock<SyncManager>(),
        purpose = Purpose.BIP84,
        peerManager = peerManager,
        dustCalculator = null,
        pluginManager = mock<PluginManager>(),
        connectionManager = mock<IConnectionManager>(),
    ).apply { transactionSender = sender }

    private fun givenPeersAvailable() {
        whenever(peerManager.peersCount).thenReturn(1)
        whenever(peerManager.readyPears()).thenReturn(listOf(readyPeer))
        whenever(initialBlockDownload.syncedPeers).thenReturn(CopyOnWriteArrayList())
    }

    private fun givenNoPeers() {
        whenever(peerManager.peersCount).thenReturn(0)
        whenever(peerManager.readyPears()).thenReturn(emptyList())
        whenever(peerManager.connected()).thenReturn(emptyList())
        whenever(initialBlockDownload.syncedPeers).thenReturn(CopyOnWriteArrayList())
    }

    private companion object {
        val MINED_BLOCK = byteArrayOf(9)
    }
}
