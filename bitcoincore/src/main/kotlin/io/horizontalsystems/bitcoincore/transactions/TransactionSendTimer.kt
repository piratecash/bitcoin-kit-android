package io.horizontalsystems.bitcoincore.transactions

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class TransactionSendTimer(private val period: Long) {

    interface Listener {
        fun onTimePassed()
    }

    var listener: Listener? = null

    private var executor: ScheduledExecutorService? = null
    private var task: ScheduledFuture<*>? = null

    @Synchronized
    fun startIfNotRunning() {
        if (task == null) {
            val newExecutor = Executors.newSingleThreadScheduledExecutor()
            executor = newExecutor
            task = newExecutor.scheduleAtFixedRate({ listener?.onTimePassed() }, period, period, TimeUnit.SECONDS)
        }
    }

    @Synchronized
    fun stop() {
        task?.let {
            it.cancel(true)
            task = null
        }
        // Every started kit runs the timer, so a stopped one must not keep its thread alive.
        executor?.shutdown()
        executor = null
    }

}
