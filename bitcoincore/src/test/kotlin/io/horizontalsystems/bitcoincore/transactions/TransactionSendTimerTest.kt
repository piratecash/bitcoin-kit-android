package io.horizontalsystems.bitcoincore.transactions

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransactionSendTimerTest {

    @Test
    fun startIfNotRunning_afterStop_ticksAgain() {
        val timer = TransactionSendTimer(period = 1)
        val ticked = CountDownLatch(1)
        timer.listener = object : TransactionSendTimer.Listener {
            override fun onTimePassed() = ticked.countDown()
        }

        timer.startIfNotRunning()
        timer.stop()
        timer.startIfNotRunning()

        try {
            assertTrue(ticked.await(5, TimeUnit.SECONDS))
        } finally {
            timer.stop()
        }
    }
}
