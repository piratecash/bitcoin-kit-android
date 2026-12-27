package io.horizontalsystems.bitcoincore.network.peer

import io.horizontalsystems.bitcoincore.network.messages.IMessage
import io.horizontalsystems.bitcoincore.network.messages.PongMessage
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile

/**
 * An answer is looked for soon after a request, then less and less often: a fixed short pause on
 * every peer of every coin would drain the battery.
 */
internal class ReadPace {

    @Volatile
    private var lastRequestMs: Long? = null
    private var lastRequest: String? = null
    private val requestSent = Semaphore(0)

    /** A pong gets no answer, and a repeated request brings nothing new: a loop must not speed itself up. */
    fun onSent(message: IMessage, nowMs: Long) {
        val request = message.toString()
        if (message is PongMessage || request == lastRequest) return

        lastRequest = request
        lastRequestMs = nowMs
        requestSent.release()
    }

    /** A new request ends the pause at once, otherwise a long pause would delay its answer. */
    fun awaitNextCheck(nowMs: Long, periodEndMs: Long) {
        if (requestSent.tryAcquire(pauseMs(nowMs, periodEndMs), TimeUnit.MILLISECONDS)) {
            requestSent.drainPermits()
        }
    }

    fun pauseMs(nowMs: Long, periodEndMs: Long): Long {
        val sinceRequestMs = lastRequestMs?.let { nowMs - it } ?: MAX_PAUSE_MS

        return sinceRequestMs.coerceIn(MIN_PAUSE_MS, MAX_PAUSE_MS).coerceAtMost(periodEndMs - nowMs)
    }

    companion object {
        const val MIN_PAUSE_MS = 50L
        const val MAX_PAUSE_MS = 1_000L
    }
}
