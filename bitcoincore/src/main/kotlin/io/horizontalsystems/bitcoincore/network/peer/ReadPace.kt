package io.horizontalsystems.bitcoincore.network.peer

import io.horizontalsystems.bitcoincore.network.messages.GetDataMessage
import io.horizontalsystems.bitcoincore.network.messages.IMessage
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.Volatile

/**
 * Requested data is looked for soon after the request, then less and less often: a fixed short pause on
 * every peer of every coin would drain the battery.
 */
internal class ReadPace {

    @Volatile
    private var lastRequestMs: Long? = null
    private var lastRequest: String? = null

    @Volatile
    private var readingThread: Thread? = null

    /** Only a request for new data is worth it: keep-alives are not urgent, and a loop must not speed itself up. */
    fun onSent(message: IMessage, nowMs: Long) {
        val request = message.toString()
        if (message !is GetDataMessage || request == lastRequest) return

        lastRequest = request
        lastRequestMs = nowMs
        LockSupport.unpark(readingThread)
    }

    /** A new request ends the pause at once, otherwise a long pause would delay its answer. */
    fun awaitNextCheck(nowMs: Long, periodEndMs: Long) {
        readingThread = Thread.currentThread()
        LockSupport.parkNanos(this, TimeUnit.MILLISECONDS.toNanos(pauseMs(nowMs, periodEndMs)))
        // An interrupted thread is never parked, so the reading loop would spin.
        if (Thread.interrupted()) throw InterruptedException()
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
