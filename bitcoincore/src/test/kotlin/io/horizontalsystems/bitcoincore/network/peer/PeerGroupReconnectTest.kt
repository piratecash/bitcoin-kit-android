package io.horizontalsystems.bitcoincore.network.peer

import io.horizontalsystems.bitcoincore.core.IConnectionManager
import io.horizontalsystems.bitcoincore.core.IPeerAddressManager
import io.horizontalsystems.bitcoincore.core.IPeerAddressSource
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.network.Network
import io.horizontalsystems.bitcoincore.network.messages.NetworkMessageParser
import io.horizontalsystems.bitcoincore.network.messages.NetworkMessageSerializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.atMost
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.never
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PeerGroupReconnectTest {

    private val hostManager = mock<IPeerAddressManager>()
    private val connectionManager = mock<IConnectionManager>()
    private val peerManager = PeerManager()
    private lateinit var peerGroup: PeerGroup

    @Before
    fun setup() {
        whenever(hostManager.getIp()).thenReturn(null)
        whenever(connectionManager.isConnected).thenReturn(true)
        peerGroup = PeerGroup(
            hostManager,
            mock<Network> { on { logTag } doReturn "TestNetwork" },
            peerManager,
            10,
            mock<NetworkMessageParser>(),
            mock<NetworkMessageSerializer>(),
            connectionManager,
            0,
            false
        ).apply { peerAddressRefreshIntervalMs = INTERVAL_MS }
    }

    @After
    fun tearDown() {
        peerGroup.stop()
    }

    @Test
    fun start_noPeersWhileConnected_keepsRetrying() {
        peerGroup.start()

        verify(hostManager, timeout(2_000).atLeast(3)).refreshPeerAddresses()
        verify(hostManager, atLeast(2)).forgetCheckedSeeds()
    }

    @Test
    fun stop_pendingReconnect_neverRetries() {
        peerGroup.start()
        peerGroup.stop()
        clearInvocations(hostManager)

        Thread.sleep(INTERVAL_MS * 6)

        verify(hostManager, never()).refreshPeerAddresses()
    }

    @Test
    fun start_afterStop_keepsRetrying() {
        peerGroup.start()
        peerGroup.stop()
        peerGroup.start()
        clearInvocations(hostManager)

        verify(hostManager, timeout(2_000).atLeast(2)).refreshPeerAddresses()
    }

    @Test
    fun reconnectTimer_repeatedAddressEvents_staysSingle() {
        peerGroup.peerAddressRefreshIntervalMs = SLOW_INTERVAL_MS
        peerGroup.start()
        repeat(20) { peerGroup.onAddAddress() }

        Thread.sleep(SLOW_INTERVAL_MS * 3 + SLOW_INTERVAL_MS / 2)

        verify(hostManager, atMost(5)).refreshPeerAddresses()
    }

    @Test
    fun reconnectTimer_peerReturnedMeanwhile_doesNothing() {
        peerGroup.peerAddressRefreshIntervalMs = SLOW_INTERVAL_MS
        peerGroup.start()
        peerManager.add(mock { on { host } doReturn "1.2.3.4" })
        clearInvocations(hostManager)

        Thread.sleep(SLOW_INTERVAL_MS * 3)

        verify(hostManager, never()).refreshPeerAddresses()
        verify(hostManager, never()).forgetCheckedSeeds()
    }

    @Test
    fun reconnectTimer_offlineTick_staysArmed() {
        whenever(connectionManager.isConnected).thenReturn(false)
        peerGroup.start()
        Thread.sleep(INTERVAL_MS * 3)

        whenever(connectionManager.isConnected).thenReturn(true)

        verify(hostManager, timeout(2_000)).refreshPeerAddresses()
    }

    @Test
    fun forgetCheckedSeeds_seedAlreadyChecked_ordinaryLookupQueriesItAgain() {
        val discover = mock<PeerDiscover>()
        val addressManager = addressManagerWithCheckedSeedA(discover)

        addressManager.forgetCheckedSeeds()
        addressManager.getIp()

        verify(discover).lookup(SEEDS)
    }

    @Test
    fun refreshPeerAddresses_seedAlreadyChecked_ordinaryLookupStillSkipsIt() {
        val discover = mock<PeerDiscover>()
        val addressManager = addressManagerWithCheckedSeedA(discover)

        addressManager.refreshPeerAddresses()
        addressManager.getIp()

        verify(discover).lookup(SEEDS)
        verify(discover).lookup(listOf("seed-b"))
    }

    @Test
    fun start_withSource_addsItsAddresses() {
        peerGroup.peerAddressSource = FakeSource { listOf("1.2.3.4") }
        peerGroup.start()

        verify(hostManager, timeout(2_000)).addIps(null, listOf("1.2.3.4"))
    }

    @Test
    fun reconnectTimer_noPeersWithSource_asksAgain() {
        val source = FakeSource { emptyList() }
        peerGroup.peerAddressSource = source
        peerGroup.start()

        source.awaitCalls(3)
    }

    @Test
    fun reconnectTimer_sourceThrows_asksAgainNextTick() {
        val uncaught = AtomicReference<Throwable>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        // On Android an exception escaping the lookup kills the app; on the JVM it only reaches this handler.
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.set(e) }
        try {
            peerGroup.peerAddressSource = FakeSource { call -> if (call == 1) error("API down") else listOf("1.2.3.4") }
            peerGroup.start()

            verify(hostManager, timeout(2_000)).addIps(null, listOf("1.2.3.4"))
            assertNull(uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test
    fun belowTarget_addressEvents_asksAtMostOncePerInterval() {
        peerGroup.peerAddressRefreshIntervalMs = SLOW_INTERVAL_MS
        peerManager.add(connectedPeer("9.9.9.9"))
        val source = FakeSource { emptyList() }
        peerGroup.peerAddressSource = source
        peerGroup.start()
        source.awaitCalls(1)

        repeat(20) { peerGroup.onAddAddress() }
        Thread.sleep(SLOW_INTERVAL_MS / 4)
        val withinInterval = source.calls.get()
        Thread.sleep(SLOW_INTERVAL_MS)
        peerGroup.onAddAddress()

        assertTrue("asked $withinInterval times within one interval", withinInterval <= 2)
        source.awaitCalls(withinInterval + 1)
    }

    @Test
    fun atTarget_withSource_neverAsksAfterStart() {
        peerGroup.peerAddressRefreshIntervalMs = SLOW_INTERVAL_MS
        repeat(10) { peerManager.add(connectedPeer("9.9.9.$it")) }
        val source = FakeSource { emptyList() }
        peerGroup.peerAddressSource = source
        peerGroup.start()
        source.awaitCalls(1)

        Thread.sleep(SLOW_INTERVAL_MS * 2)
        repeat(5) { peerGroup.onAddAddress() }
        Thread.sleep(SLOW_INTERVAL_MS / 2)

        assertEquals(1, source.calls.get())
    }

    @Test
    fun slowSource_neverAskedTwiceAtOnce() {
        val source = FakeSource { delay(INTERVAL_MS * 6); emptyList() }
        peerGroup.peerAddressSource = source
        peerGroup.start()

        source.awaitCalls(2)

        assertEquals(1, source.maxRunning.get())
    }

    @Test
    fun stop_sourceInFlight_cancelsItAndAddsNothing() {
        val cancelled = AtomicBoolean()
        val source = FakeSource {
            try {
                delay(SLOW_INTERVAL_MS)
            } catch (e: CancellationException) {
                cancelled.set(true)
                throw e
            }
            listOf("1.2.3.4")
        }
        peerGroup.peerAddressSource = source
        peerGroup.start()
        source.awaitCalls(1)

        peerGroup.stop()
        Thread.sleep(SLOW_INTERVAL_MS * 2)

        verify(hostManager, never()).addIps(null, listOf("1.2.3.4"))
        assertTrue(cancelled.get())
    }

    @Test
    fun restart_blockedSourceStillRunning_notAskedTwice() {
        val source = FakeSource { call ->
            if (call == 1) {
                Thread.sleep(SLOW_INTERVAL_MS * 2)
                listOf("1.2.3.4")
            } else {
                listOf("5.6.7.8")
            }
        }
        peerGroup.peerAddressSource = source
        peerGroup.start()
        source.awaitCalls(1)

        peerGroup.stop()
        peerGroup.start()

        verify(hostManager, timeout(2_000)).addIps(null, listOf("5.6.7.8"))
        verify(hostManager, never()).addIps(null, listOf("1.2.3.4"))
        assertEquals(1, source.maxRunning.get())
    }

    @Test
    fun start_restartWithinInterval_asksSourceAgain() {
        peerGroup.peerAddressRefreshIntervalMs = 10_000
        val source = FakeSource { emptyList() }
        peerGroup.peerAddressSource = source
        peerGroup.start()
        source.awaitCalls(1)
        // Let the first lookup finish: one still running is meant to block a second (see the blocked-source test).
        Thread.sleep(INTERVAL_MS)

        peerGroup.stop()
        peerGroup.start()

        source.awaitCalls(2)
    }

    @Test
    fun offlineGroup_neverAsksSource() {
        whenever(connectionManager.isConnected).thenReturn(false)
        val source = FakeSource { emptyList() }
        peerGroup.peerAddressSource = source
        peerGroup.start()

        Thread.sleep(INTERVAL_MS * 5)

        assertEquals(0, source.calls.get())
    }

    private fun connectedPeer(ip: String) = mock<Peer> {
        on { host } doReturn ip
        on { connected } doReturn true
    }

    private class FakeSource(private val answer: suspend (call: Int) -> List<String>) : IPeerAddressSource {
        val calls = AtomicInteger()
        val maxRunning = AtomicInteger()
        private val running = AtomicInteger()

        override suspend fun peerAddresses(): List<String> {
            val call = calls.incrementAndGet()
            maxRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                return answer(call)
            } finally {
                running.decrementAndGet()
            }
        }

        fun awaitCalls(count: Int) {
            val deadline = System.currentTimeMillis() + 2_000
            while (calls.get() < count) {
                check(System.currentTimeMillis() < deadline) { "source asked ${calls.get()} times, expected $count" }
                Thread.sleep(5)
            }
        }
    }

    private fun addressManagerWithCheckedSeedA(discover: PeerDiscover): PeerAddressManager {
        val storage = mock<IStorage> {
            on { getLeastScoreFastestPeerAddressExcludingIps(any()) } doReturn null
        }
        return PeerAddressManager(
            mock<Network> {
                on { dnsSeeds } doReturn SEEDS
                on { logTag } doReturn "TestNetwork"
            },
            storage
        ).apply {
            replaceDiscover(discover)
            addIps("seed-a", listOf("1.1.1.1"))
        }
    }

    private fun PeerAddressManager.replaceDiscover(discover: PeerDiscover) {
        PeerAddressManager::class.java.getDeclaredField("peerDiscover").apply {
            isAccessible = true
            set(this@replaceDiscover, discover)
        }
    }

    private companion object {
        const val INTERVAL_MS = 50L
        const val SLOW_INTERVAL_MS = 200L
        val SEEDS = listOf("seed-a", "seed-b")
    }
}
