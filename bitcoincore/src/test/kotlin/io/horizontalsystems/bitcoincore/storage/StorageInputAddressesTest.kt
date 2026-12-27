package io.horizontalsystems.bitcoincore.storage

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionInput
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StorageInputAddressesTest {
    private lateinit var database: CoreDatabase
    private lateinit var storage: Storage

    private val original = byteArrayOf(1)
    private val replacement = byteArrayOf(2)

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            CoreDatabase::class.java
        ).allowMainThreadQueries().build()
        storage = Storage(database)
        listOf(original, replacement).forEach { hash ->
            database.transaction.insert(Transaction().apply { this.hash = hash })
        }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun updateInputAddresses_inputOwnedByReplacement_keepsOwnerAndAddress() {
        database.input.insert(input(original, ""))
        database.input.insert(input(replacement, "B"))

        storage.updateInputAddresses(listOf(input(original, "A")))

        val stored = database.input.getInputs(SPENT_HASH, 0).single()
        assertArrayEquals(replacement, stored.transactionHash)
        assertEquals("B", stored.address)
    }

    @Test
    fun updateInputAddresses_ownInput_changesOnlyAddress() {
        database.input.insert(input(original, "").apply { sigScript = byteArrayOf(5) })

        storage.updateInputAddresses(listOf(input(original, "A")))

        val stored = database.input.getInputs(SPENT_HASH, 0).single()
        assertEquals("A", stored.address)
        assertArrayEquals(byteArrayOf(5), stored.sigScript)
    }

    private fun input(owner: ByteArray, address: String) = TransactionInput(
        previousOutputTxHash = SPENT_HASH,
        previousOutputIndex = 0,
        sequence = 1
    ).apply {
        transactionHash = owner
        this.address = address
    }

    private companion object {
        val SPENT_HASH = byteArrayOf(7)
    }
}
