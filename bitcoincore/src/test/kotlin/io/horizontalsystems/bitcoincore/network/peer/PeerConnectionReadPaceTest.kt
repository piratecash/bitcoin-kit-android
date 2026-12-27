package io.horizontalsystems.bitcoincore.network.peer

import io.horizontalsystems.bitcoincore.io.BitcoinInput
import io.horizontalsystems.bitcoincore.network.Network
import io.horizontalsystems.bitcoincore.network.messages.IMessage
import io.horizontalsystems.bitcoincore.network.messages.PingMessage
import io.horizontalsystems.bitcoincore.network.transport.IDeadlineReader
import io.horizontalsystems.bitcoincore.network.transport.IPeerTransport
import io.horizontalsystems.bitcoincore.network.transport.ITransportFactory
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class PeerConnectionReadPaceTest {

    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val sendingExecutor = Executors.newSingleThreadExecutor()
    private val answers = CountDownLatch(EXCHANGES)
    private val ticks = AtomicInteger()
    private lateinit var connection: PeerConnection

    private val listener = object : PeerConnection.Listener {
        override fun socketConnected(address: InetAddress) = connection.sendMessage(PingMessage(1))
        override fun disconnected(e: Exception?) = Unit
        override fun onTimePeriodPassed() {
            ticks.incrementAndGet()
        }

        override fun onMessage(message: IMessage) {
            answers.countDown()
            connection.sendMessage(PingMessage((message as PingMessage).nonce + 1))
        }
    }

    @After
    fun tearDown() {
        connection.close()
        server.close()
        sendingExecutor.shutdownNow()
    }

    @Test
    fun run_eachRequestFollowsPreviousAnswer_doesNotSpendPeriodOnEachAnswer() {
        thread(isDaemon = true) { server.accept().use { it.getInputStream().copyTo(it.getOutputStream()) } }
        connection = connection()

        thread(isDaemon = true) { connection.run() }

        val allAnswered = answers.await(EXCHANGES / 2L, TimeUnit.SECONDS)

        assertTrue("answers left: ${answers.count}", allAnswered)
        assertTrue("timeouts are checked once a second, ticks: $ticks", ticks.get() < EXCHANGES / 2)
    }

    private fun connection() = PeerConnection(
        host = server.inetAddress.hostAddress,
        network = mock<Network> {
            on { logTag } doReturn "TestNetwork"
            on { port } doReturn server.localPort
        },
        listener = listener,
        sendingExecutor = sendingExecutor,
        useV2 = false,
        generation = 0,
        transportFactory = object : ITransportFactory {
            override fun create(useV2: Boolean) = OneByteTransport()
        },
    )

    private class OneByteTransport : IPeerTransport {
        override val isEncrypted = false
        override fun connect(deadlineReader: IDeadlineReader, output: OutputStream) = Unit
        override fun readMessage(input: BitcoinInput): IMessage = PingMessage(input.readByte().toLong())
        override fun writeMessage(message: IMessage, output: OutputStream) =
            output.write((message as PingMessage).nonce.toInt())
        override fun close() = Unit
    }

    private companion object {
        const val EXCHANGES = 10
    }
}
