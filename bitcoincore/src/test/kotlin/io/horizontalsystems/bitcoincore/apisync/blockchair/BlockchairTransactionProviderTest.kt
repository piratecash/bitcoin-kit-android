package io.horizontalsystems.bitcoincore.apisync.blockchair

import io.horizontalsystems.bitcoincore.apisync.model.TransactionItem
import io.horizontalsystems.bitcoincore.managers.ApiManagerException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class BlockchairTransactionProviderTest {

    private val api = mock<Api>()
    private val blockHashFetcher = mock<IBlockHashFetcher>()
    private val provider = BlockchairTransactionProvider(api, blockHashFetcher)

    @Test
    fun confirmedTransactions_unconfirmedRows_areDropped() {
        whenever(api.transactions(any(), anyOrNull())).thenReturn(listOf(item(-1), item(0), item(100)))

        assertEquals(listOf(100), provider.confirmedTransactions(listOf("address"), 0).map { it.blockHeight })
    }

    /** A restore that ignored an unconfirmed payment would end before the addresses after it. */
    @Test
    fun transactions_unconfirmedRowIsRefusedByServer_failsInsteadOfIgnoringIt() {
        whenever(api.transactions(any(), anyOrNull())).thenReturn(listOf(item(-1), item(100)))
        whenever(blockHashFetcher.fetch(listOf(-1, 100))).thenAnswer { throw ApiManagerException.Other("Unexpected error 400") }

        assertThrows(ApiManagerException.Other::class.java) { provider.transactions(listOf("address"), null) }
    }

    /** The scans that use this method have no other sign that the address has a history. */
    @Test
    fun transactions_emptyAndUnknownHashes_keepsTheEmptyAndSkipsTheUnknown() {
        whenever(api.transactions(any(), anyOrNull())).thenReturn(listOf(item(100), item(200)))
        whenever(blockHashFetcher.fetch(any())).thenReturn(mapOf(100 to ""))

        assertEquals(listOf(100), provider.transactions(listOf("address"), null).map { it.blockHeight })
    }

    @Test
    fun resolveBlockHashes_emptyHash_fails() {
        whenever(blockHashFetcher.fetch(any())).thenReturn(mapOf(100 to ""))

        assertThrows(ApiManagerException.Other::class.java) { provider.resolveBlockHashes(listOf(item(100))) }
    }

    private fun item(height: Int) = TransactionItem("", height, mutableListOf())
}
