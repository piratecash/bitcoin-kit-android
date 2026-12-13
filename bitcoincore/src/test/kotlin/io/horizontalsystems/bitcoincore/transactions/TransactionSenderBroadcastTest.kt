package io.horizontalsystems.bitcoincore.transactions

import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import io.horizontalsystems.bitcoincore.BitcoinCore.SendType
import io.horizontalsystems.bitcoincore.Fixtures
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairApi
import io.horizontalsystems.bitcoincore.blocks.InitialBlockDownload
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.models.RawTransactionBroadcastStatus
import io.horizontalsystems.bitcoincore.models.SentTransaction
import io.horizontalsystems.bitcoincore.network.peer.Peer
import io.horizontalsystems.bitcoincore.extensions.toHexString
import io.horizontalsystems.bitcoincore.network.peer.PeerManager
import io.horizontalsystems.bitcoincore.network.peer.task.SendTransactionTask
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class TransactionSenderBroadcastTest {

    private val transaction: FullTransaction = Fixtures.transactionP2WPKH

    private lateinit var transactionSyncer: TransactionSyncer
    private lateinit var peerManager: PeerManager
    private lateinit var initialBlockDownload: InitialBlockDownload
    private lateinit var storage: IStorage
    private lateinit var timer: TransactionSendTimer
    private lateinit var blockchairApi: BlockchairApi
    private lateinit var readyPeer: Peer

    @Before
    fun setup() {
        transactionSyncer = mock()
        peerManager = mock()
        initialBlockDownload = mock()
        storage = mock()
        timer = mock()
        blockchairApi = mock()
        readyPeer = mock {
            on { ready } doReturn true
            on { host } doReturn "0.0.0.1"
        }
        whenever(storage.getExternalSentTransactions()).thenReturn(emptyList())
    }

    @Test
    fun broadcastRawTransaction_p2pWithPeers_relaysToPeerAndQueuesExternalRetry() = runBlocking {
        givenPeersAvailable()
        val captor = argumentCaptor<SentTransaction>()

        val status = sender(SendType.P2P).broadcastRawTransaction(transaction, RAW_HEX)

        verify(readyPeer).addTask(any<SendTransactionTask>())
        verify(storage).addSentTransaction(captor.capture())

        assertEquals(RawTransactionBroadcastStatus.Submitted, status)
        val sentTransaction = captor.firstValue
        assertTrue(sentTransaction.external)
        assertEquals(RAW_HEX, sentTransaction.rawTransactionHex)
    }

    @Test
    fun broadcastRawTransaction_p2pNoPeers_queuesRetryWithoutThrowing() = runBlocking {
        givenNoPeers()
        val captor = argumentCaptor<SentTransaction>()

        val status = sender(SendType.P2P).broadcastRawTransaction(transaction, RAW_HEX)

        verify(storage).addSentTransaction(captor.capture())
        verify(timer, atLeastOnce()).startIfNotRunning()
        assertEquals(RawTransactionBroadcastStatus.Queued, status)
        assertTrue(captor.lastValue.external)
        assertEquals(RAW_HEX, captor.lastValue.rawTransactionHex)
    }

    @Test
    fun broadcastRawTransaction_apiAccepts_pushesViaApiWithoutPeerRelay() = runBlocking {
        givenPeersAvailable()

        val status = sender(SendType.API(blockchairApi)).broadcastRawTransaction(transaction, RAW_HEX)

        verify(blockchairApi).broadcastTransaction(RAW_HEX)
        verify(readyPeer, never()).addTask(any<SendTransactionTask>())
        assertEquals(RawTransactionBroadcastStatus.Submitted, status)
    }

    @Test
    fun broadcastRawTransaction_apiFails_fallsBackToPeerRelay() = runBlocking {
        givenPeersAvailable()
        whenever(blockchairApi.broadcastTransaction(RAW_HEX)).thenThrow(RuntimeException("api down"))

        val status = sender(SendType.API(blockchairApi)).broadcastRawTransaction(transaction, RAW_HEX)

        verify(blockchairApi).broadcastTransaction(RAW_HEX)
        verify(readyPeer).addTask(any<SendTransactionTask>())
        assertEquals(RawTransactionBroadcastStatus.Submitted, status)
    }

    @Test
    fun broadcastRawTransaction_apiCancelled_propagatesAndSkipsPeerRelay() {
        givenPeersAvailable()
        whenever(blockchairApi.broadcastTransaction(RAW_HEX)).thenThrow(CancellationException("cancelled"))

        assertThrows(CancellationException::class.java) {
            runBlocking { sender(SendType.API(blockchairApi)).broadcastRawTransaction(transaction, RAW_HEX) }
        }

        verify(readyPeer, never()).addTask(any<SendTransactionTask>())
    }

    @Test
    fun sendPendingTransactions_externalRawTx_retriesViaP2P() {
        val sentTransaction = SentTransaction(transaction.header.hash, RAW_HEX).apply {
            lastSendTime = 0
        }
        givenPeersAvailable()
        whenever(transactionSyncer.getNewTransactions()).thenReturn(emptyList())
        whenever(storage.getExternalSentTransactions()).thenReturn(listOf(sentTransaction))
        whenever(storage.getSentTransaction(transaction.header.hash)).thenReturn(sentTransaction)

        sender(SendType.P2P).sendPendingTransactions()

        verify(readyPeer).addTask(any<SendTransactionTask>())
        verify(storage).updateSentTransaction(sentTransaction)
    }

    @Test
    fun sendPendingTransactions_externalRawTxWithMissingHex_dropsQueueItem() {
        val sentTransaction = SentTransaction(transaction.header.hash).apply {
            external = true
            rawTransactionHex = null
        }
        whenever(transactionSyncer.getNewTransactions()).thenReturn(emptyList())
        whenever(storage.getExternalSentTransactions()).thenReturn(listOf(sentTransaction))

        sender(SendType.P2P).sendPendingTransactions()

        verify(storage).deleteSentTransaction(sentTransaction)
        verify(readyPeer, never()).addTask(any<SendTransactionTask>())
    }

    @Test
    fun transactionsRelayed_externalTx_deletesSentTransaction() {
        val sentTransaction = SentTransaction(transaction.header.hash, RAW_HEX)
        whenever(storage.getSentTransaction(transaction.header.hash)).thenReturn(sentTransaction)

        val sender = sender(SendType.P2P)

        sender.transactionsRelayed(listOf(transaction))

        verify(storage).deleteSentTransaction(sentTransaction)
    }

    @Test
    fun handleCompletedTask_untrackedForeignTxRequestedByPeer_recordsNoDiagnosticsOrRetries() {
        val sender = sender(SendType.P2P)
        val task = SendTransactionTask(transaction).apply {
            completionReason = SendTransactionTask.CompletionReason.REQUESTED_BY_PEER
            owner = sender
        }

        val handled = sender.handleCompletedTask(readyPeer, task)

        assertTrue(handled)
        verify(storage, never()).addSentTransaction(any())
        verify(storage, never()).updateSentTransaction(any())
        verify(storage, never()).deleteSentTransaction(any())
        assertTrue(
            "Foreign transaction must not leave in-memory diagnostics entries",
            broadcastDiagnosticsOf(sender).isEmpty()
        )
    }

    @Test
    fun handleCompletedTask_externalTxRetriesExhausted_deletesWithoutInvalidatingTransaction() {
        val sentTransaction = SentTransaction(transaction.header.hash, RAW_HEX).apply {
            retriesCount = 9
            sendSuccess = false
        }
        val sender = sender(SendType.P2P)
        val task = SendTransactionTask(transaction).apply {
            completionReason = SendTransactionTask.CompletionReason.TIMEOUT
            owner = sender
        }

        whenever(storage.getSentTransaction(transaction.header.hash)).thenReturn(sentTransaction)

        sender.handleCompletedTask(readyPeer, task)

        verify(transactionSyncer, never()).handleInvalid(transaction)
        verify(storage).deleteSentTransaction(sentTransaction)
    }

    @Test
    fun sendPendingTransactions_soleSyncedReadyPeer_sendsThroughIt() {
        whenever(peerManager.peersCount).thenReturn(1)
        whenever(peerManager.readyPears()).thenReturn(listOf(readyPeer))
        whenever(initialBlockDownload.syncedPeers).thenReturn(CopyOnWriteArrayList(listOf(readyPeer)))
        givenOwnNewTransaction()

        sender(SendType.P2P, minConnectedPeerSize = 1).sendPendingTransactions()

        verify(readyPeer).addTask(any<SendTransactionTask>())
    }

    @Test
    fun sendPendingTransactions_ownTxNoRecipients_startsTimerOnceWithoutRow() {
        givenNoPeers()
        givenOwnNewTransaction()

        sender(SendType.P2P).sendPendingTransactions()

        verify(timer).startIfNotRunning()
        verify(storage, never()).recordBroadcastAttemptIfPending(any())
        verify(storage, never()).addSentTransaction(any())
    }

    @Test
    fun onTimePassed_peersAvailableAfterQueuedSend_sendsTransaction() {
        givenNoPeers()
        givenOwnNewTransaction()
        val sender = sender(SendType.P2P)
        sender.sendPendingTransactions()
        givenPeersAvailable()

        sender.onTimePassed()

        verify(readyPeer).addTask(any<SendTransactionTask>())
    }

    @Test
    fun onTimePassed_nothingPending_stopsTimer() {
        whenever(transactionSyncer.getNewTransactions()).thenReturn(emptyList())

        sender(SendType.P2P).onTimePassed()

        verify(timer).stop()
    }

    @Test
    fun resumeNetwork_notPaused_startsRetryTimer() {
        sender(SendType.P2P).resumeNetwork()

        verify(timer).startIfNotRunning()
    }

    @Test
    fun rebroadcastTransaction_throttledRowAtRetryLimit_sendsAndRestartsRetryBudget() = runBlocking {
        val sentTransaction = SentTransaction(transaction.header.hash).apply {
            retriesCount = 9
            lastSendTime = System.currentTimeMillis()
            sendSuccess = true
        }
        givenPeersAvailable()
        givenOwnNewTransaction()
        whenever(storage.getSentTransaction(transaction.header.hash)).thenReturn(sentTransaction)
        val sender = sender(SendType.P2P)
        val taskCaptor = argumentCaptor<SendTransactionTask>()

        val result = sender.rebroadcastTransaction(transaction.header.hash)
        verify(readyPeer).addTask(taskCaptor.capture())
        sender.handleCompletedTask(readyPeer, taskCaptor.firstValue.apply {
            completionReason = SendTransactionTask.CompletionReason.TIMEOUT
        })

        assertEquals(RebroadcastResult.Submitted(1), result)
        assertEquals(1, sentTransaction.retriesCount)
        verify(transactionSyncer, never()).handleInvalid(any())
    }

    @Test
    fun rebroadcastTransaction_p2pNoPeers_noRecipientsWithoutRow() = runBlocking {
        givenNoPeers()
        givenOwnNewTransaction()

        val result = sender(SendType.P2P).rebroadcastTransaction(transaction.header.hash)

        assertEquals(RebroadcastResult.NoRecipients, result)
        verify(timer).startIfNotRunning()
        verify(storage, never()).recordBroadcastAttemptIfPending(any())
        verify(storage, never()).addSentTransaction(any())
    }

    @Test
    fun rebroadcastTransaction_networkPaused_noRecipientsWithoutSending() = runBlocking {
        givenPeersAvailable()
        givenOwnNewTransaction()
        val sender = sender(SendType.P2P)
        sender.pauseNetwork()

        val result = sender.rebroadcastTransaction(transaction.header.hash)

        assertEquals(RebroadcastResult.NoRecipients, result)
        verify(readyPeer, never()).addTask(any())
    }

    @Test
    fun rebroadcastTransaction_transactionGone_notPending() = runBlocking {
        givenPeersAvailable()

        val result = sender(SendType.P2P).rebroadcastTransaction(transaction.header.hash)

        assertEquals(RebroadcastResult.NotPending, result)
        verify(readyPeer, never()).addTask(any())
    }

    private fun sender(sendType: SendType, minConnectedPeerSize: Int = 2) = TransactionSender(
        transactionSyncer,
        peerManager,
        initialBlockDownload,
        storage,
        timer,
        BaseTransactionSerializer(),
        sendType,
        allowBroadcastFromUnsyncedPeers = true,
        minConnectedPeerSize = minConnectedPeerSize,
    )

    private fun givenOwnNewTransaction() {
        whenever(transactionSyncer.getNewTransactions()).thenReturn(listOf(transaction))
        whenever(storage.getFullTransaction(transaction.header.hash)).thenReturn(transaction)
        whenever(storage.recordBroadcastAttemptIfPending(any())).thenReturn(true)
    }

    private fun broadcastDiagnosticsOf(sender: TransactionSender): Map<*, *> {
        return TransactionSender::class.java
            .getDeclaredField("broadcastDiagnostics")
            .apply { isAccessible = true }
            .get(sender) as Map<*, *>
    }

    private fun givenPeersAvailable() {
        whenever(peerManager.peersCount).thenReturn(2)
        whenever(peerManager.readyPears()).thenReturn(listOf(readyPeer))
        whenever(initialBlockDownload.syncedPeers).thenReturn(CopyOnWriteArrayList())
    }

    private fun givenNoPeers() {
        whenever(peerManager.peersCount).thenReturn(0)
        whenever(peerManager.readyPears()).thenReturn(emptyList())
        whenever(initialBlockDownload.syncedPeers).thenReturn(CopyOnWriteArrayList())
    }

    private companion object {
        val RAW_HEX = BaseTransactionSerializer().serialize(Fixtures.transactionP2WPKH).toHexString()
    }
}
