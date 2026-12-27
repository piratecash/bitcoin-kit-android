package io.horizontalsystems.bitcoincore.network.peer

import io.horizontalsystems.bitcoincore.network.messages.PingMessage
import io.horizontalsystems.bitcoincore.network.messages.PongMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadPaceTest {

    private val pace = ReadPace()

    @Test
    fun pauseMs_nothingRequestedYet_lastsWholePeriod() {
        assertEquals(1_000L, pace.pauseMs(REQUEST_TIME, REQUEST_TIME + 1_000))
    }

    @Test
    fun pauseMs_answerDoesNotCome_growsBackToOneSecond() {
        pace.onSent(PingMessage(1), REQUEST_TIME)

        assertEquals(listOf(50L, 50L, 100L, 200L, 400L, 800L, 1_000L), pausesAfterRequest())
    }

    @Test
    fun pauseMs_sameRequestRepeated_doesNotSpeedUpAgain() {
        pace.onSent(PingMessage(1), REQUEST_TIME)
        pace.onSent(PingMessage(1), REQUEST_TIME + 800)

        assertEquals(800L, pace.pauseMs(REQUEST_TIME + 800, NO_PERIOD_END))
    }

    @Test
    fun pauseMs_nextRequest_speedsUpAgain() {
        pace.onSent(PingMessage(1), REQUEST_TIME)
        pace.onSent(PingMessage(2), REQUEST_TIME + 800)

        assertEquals(50L, pace.pauseMs(REQUEST_TIME + 800, NO_PERIOD_END))
    }

    @Test
    fun pauseMs_onlyPongSent_staysOneSecond() {
        pace.onSent(PongMessage(1), REQUEST_TIME)

        assertEquals(1_000L, pace.pauseMs(REQUEST_TIME, NO_PERIOD_END))
    }

    @Test
    fun pauseMs_periodEndsSooner_doesNotDelayTimeoutCheck() {
        assertEquals(100L, pace.pauseMs(REQUEST_TIME + 900, REQUEST_TIME + 1_000))
    }

    private fun pausesAfterRequest() = generateSequence(0L to 0L) { (elapsed, _) ->
        val pause = pace.pauseMs(REQUEST_TIME + elapsed, NO_PERIOD_END)
        elapsed + pause to pause
    }.drop(1).take(7).map { it.second }.toList()

    private companion object {
        const val REQUEST_TIME = 10_000L
        const val NO_PERIOD_END = Long.MAX_VALUE
    }
}
