package io.horizontalsystems.bitcoincore.network.peer

import io.horizontalsystems.bitcoincore.core.IConnectionManager
import io.horizontalsystems.bitcoincore.core.IPeerAddressManager
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.network.Network
import io.horizontalsystems.bitcoincore.network.messages.NetworkMessageParser
import io.horizontalsystems.bitcoincore.network.messages.NetworkMessageSerializer
import org.junit.After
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
