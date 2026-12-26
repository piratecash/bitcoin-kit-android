package io.horizontalsystems.bitcoincore.apisync.blockchair

import io.horizontalsystems.bitcoincore.managers.ApiManager
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class BlockchairApiPagingTest {

    private val server = MockWebServer()

    @Before
    fun setup() = server.start()

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun transactions_fullPageWithUnconfirmedRow_nextPageStartsAtTheRawOffset() {
        enqueuePage(listOf(-1) + (1 until PAGE_SIZE).map { TOP_HEIGHT - it })
        enqueuePage(listOf(5))

        val transactions = api().transactions(listOf(ADDRESS), 0)

        assertEquals(listOf("0", "$PAGE_SIZE"), requestedOffsets())
        assertEquals(PAGE_SIZE, transactions.size)
        assertEquals(5, transactions.last().blockHeight)
    }

    @Test
    fun transactions_stopHeightInsideFullPage_nextPageIsNotRequested() {
        enqueuePage((0 until PAGE_SIZE).map { TOP_HEIGHT - it })

        val transactions = api().transactions(listOf(ADDRESS), TOP_HEIGHT - 10)

        assertEquals(listOf("0"), requestedOffsets())
        assertEquals(10, transactions.size)
    }

    @Test
    fun transactions_laterPageNotFound_keepsReceivedPages() {
        enqueuePage((0 until PAGE_SIZE).map { TOP_HEIGHT - it })
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"data":null,"context":{"code":404}}"""))

        assertEquals(PAGE_SIZE, api().transactions(listOf(ADDRESS), null).size)
        assertEquals(listOf("0", "$PAGE_SIZE"), requestedOffsets())
    }

    @Test
    fun blockHashes_noHeightIsKnown_failsInsteadOfReturningEmpty() {
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"data":null,"context":{"code":404}}"""))

        repeat(2) {
            assertThrows(Exception::class.java) { api().blockHashes(listOf(TOP_HEIGHT)) }
        }
        assertEquals(2, server.requestCount)
    }

    private fun api() = BlockchairApi("bitcoin", null, ApiManager(server.url("").toString().trimEnd('/')))

    private fun enqueuePage(heights: List<Int>) {
        val rows = heights.joinToString(",") {
            """{"hash":"tx$it","block_id":$it,"balance_change":1,"address":"$ADDRESS"}"""
        }
        server.enqueue(MockResponse().setBody("""{"data":{"addresses":{"$ADDRESS":{"script_hex":""}},"transactions":[$rows]}}"""))
    }

    private fun requestedOffsets() = List(server.requestCount) {
        requireNotNull(server.takeRequest().path).substringAfter("offset=")
    }

    private companion object {
        const val PAGE_SIZE = 10_000
        const val TOP_HEIGHT = 900_000
        const val ADDRESS = "1address"
    }
}
