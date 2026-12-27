package io.horizontalsystems.bitcoincore.transactions

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.bitcoincore.apisync.blockchair.Api
import io.horizontalsystems.bitcoincore.apisync.blockchair.ApiInput
import io.horizontalsystems.bitcoincore.apisync.blockchair.ApiTransaction
import io.horizontalsystems.bitcoincore.apisync.blockchair.FullApiTransaction
import io.horizontalsystems.bitcoincore.blocks.IBlockchainDataListener
import io.horizontalsystems.bitcoincore.extensions.toReversedHex
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.BlockHeader
import io.horizontalsystems.bitcoincore.storage.CoreDatabase
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import io.horizontalsystems.bitcoincore.storage.Storage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class AddressExtractorTest {
    private lateinit var database: CoreDatabase
    private lateinit var storage: Storage

    private val transactionHash = byteArrayOf(1, 2, 3)
    private val blockHash = byteArrayOf(9)
    private val requests = mutableListOf<List<String>>()
    private val notifications = mutableListOf<Pair<List<Transaction>, Block?>>()
    private var writes = 0
    private var respond: () -> List<FullApiTransaction> = { emptyList() }

    private val api = mock<Api> {
        onBlocking { getTransactions(any()) } doSuspendableAnswer {
            requests += it.getArgument<List<String>>(0)
            respond()
        }
    }

    private val listener = object : IBlockchainDataListener {
        override fun onBlockInsert(block: Block) = Unit
        override fun onTransactionsDelete(hashes: List<String>) = Unit
        override fun onTransactionsUpdate(inserted: List<Transaction>, updated: List<Transaction>, block: Block?) {
            notifications += updated to block
        }
    }

    private lateinit var extractor: AddressExtractor

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            CoreDatabase::class.java
        ).allowMainThreadQueries().build()
        storage = object : Storage(database) {
            override fun updateInputAddresses(inputs: List<TransactionInput>) {
                writes++
                super.updateInputAddresses(inputs)
            }
        }.apply { setTransactionSerializer(BaseTransactionSerializer()) }
        extractor = AddressExtractor(api, storage, listener, "test")
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun requestInputs_sameSequenceApiOrderReversed_eachInputGetsItsOwnAddress() {
        insertTransaction(input(0, ""), input(1, ""), input(2, ""))
        respond = { listOf(response(apiInput(2, "C"), apiInput(1, "B"), apiInput(0, "A"))) }

        requestInputs()

        assertEquals(listOf("A", "B", "C"), storedAddresses())
    }

    @Test
    fun requestInputs_responseWithoutSpendingData_mapsByPosition() {
        insertTransaction(input(0, ""), input(1, ""))
        respond = {
            listOf(response(positionalApiInput("A"), positionalApiInput("B")))
        }

        requestInputs()

        assertEquals(listOf("A", "B"), storedAddresses())
    }

    @Test
    fun requestInputs_storedAddressRepeatedByOldMatching_correctedAndNotifiedOnce() {
        insertTransaction(input(0, "A"), input(1, "A"))
        respond = { listOf(response(apiInput(0, "A"), apiInput(1, "B"))) }

        requestInputs()
        requestInputs()

        assertEquals(listOf("A", "B"), storedAddresses())
        assertEquals(1, requests.size)
        assertEquals(1, notifications.size)
    }

    @Test
    fun requestInputs_addressReallyRepeats_requestedOnceWithoutWriteOrNotification() {
        insertTransaction(input(0, "A"), input(1, "A"))
        respond = { listOf(response(apiInput(0, "A"), apiInput(1, "A"))) }

        requestInputs()
        requestInputs()

        assertEquals(1, requests.size)
        assertEquals(0, writes)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun requestInputs_emptyAddressesResolvedToSameAddress_notRequestedAgain() {
        insertTransaction(input(0, ""), input(1, ""))
        respond = { listOf(response(apiInput(0, "A"), apiInput(1, "A"))) }

        requestInputs()
        requestInputs()

        assertEquals(listOf("A", "A"), storedAddresses())
        assertEquals(1, requests.size)
    }

    @Test
    fun requestInputs_blankRecipient_keepsStoredAddress() {
        insertTransaction(input(0, "A"), input(1, "A"))
        respond = { listOf(response(apiInput(0, ""), apiInput(1, "B"))) }

        requestInputs()

        assertEquals(listOf("A", "B"), storedAddresses())
    }

    @Test
    fun requestInputs_inputWithoutWalletAddress_clearsRepeatedAddress() {
        insertTransaction(input(0, "A"), input(1, "A"))
        respond = { listOf(response(apiInput(0, "A"), apiInput(1, "X", type = "witness_unknown"))) }

        requestInputs()

        assertEquals(listOf("A", null), storedAddresses())
    }

    @Test
    fun requestInputs_recheckFailedOrMissingInResponse_retriedNextTime() {
        insertTransaction(input(0, "A"), input(1, "A"))

        respond = { throw IOException() }
        requestInputs()
        respond = { emptyList() }
        requestInputs()
        respond = { listOf(response(apiInput(0, "A"), apiInput(1, "B"))) }
        requestInputs()

        assertEquals(listOf("A", "B"), storedAddresses())
    }

    @Test
    fun requestInputs_repeatedAddressDerivedLocally_notRequested() {
        insertTransaction(input(0, "A", payload = byteArrayOf(1)), input(1, "A", payload = byteArrayOf(1)))

        requestInputs()

        assertTrue(requests.isEmpty())
    }

    @Test
    fun requestInputs_outgoing_notRequested() {
        insertTransaction(input(0, "A"), input(1, "A"), outgoing = true)

        requestInputs()

        assertTrue(requests.isEmpty())
    }

    @Test
    fun requestInputs_inputStaysUnresolved_secondResponseNotWrittenOrNotified() {
        insertTransaction(input(0, ""), input(1, ""))
        respond = { listOf(response(apiInput(0, "A"), apiInput(1, ""))) }

        requestInputs()
        requestInputs()

        assertEquals(2, requests.size)
        assertEquals(1, writes)
        assertEquals(1, notifications.size)
    }

    @Test
    fun requestInputs_confirmedDuringRequest_keepsConfirmationAndReportsItsBlock() {
        insertTransaction(input(0, ""))
        respond = {
            confirmTransaction()
            listOf(response(apiInput(0, "A")))
        }

        requestInputs()

        assertArrayEquals(blockHash, storage.getTransaction(transactionHash)?.blockHash)
        val (updated, block) = notifications.single()
        assertArrayEquals(blockHash, updated.single().blockHash)
        assertArrayEquals(blockHash, block?.headerHash)
    }

    private fun requestInputs() = runBlocking {
        extractor.requestInputsInternal(listOf(requireNotNull(storage.getFullTransaction(transactionHash))))
    }

    private fun storedAddresses() = storage.getFullTransaction(transactionHash)?.inputs?.map { it.address }

    private fun insertTransaction(vararg inputs: TransactionInput, outgoing: Boolean = false) {
        val header = Transaction().apply {
            hash = transactionHash
            status = Transaction.Status.RELAYED
            isMine = true
            isOutgoing = outgoing
        }
        inputs.forEach { it.transactionHash = transactionHash }
        storage.addTransaction(
            FullTransaction(header, inputs.toList(), emptyList(), forceHashUpdate = false).apply {
                setHash(transactionHash)
            }
        )
    }

    private fun confirmTransaction() {
        database.block.insert(Block(BlockHeader(1, byteArrayOf(), byteArrayOf(), 1, 1, 1, blockHash), 1))
        val header = requireNotNull(storage.getTransaction(transactionHash))
        storage.updateTransaction(header.apply { blockHash = this@AddressExtractorTest.blockHash })
    }

    // Inputs 0 and 1 share the hash, 0 and 2 share the index: neither identifies an input alone.
    private fun previousHash(index: Int) = byteArrayOf(7, (index / 2).toByte())
    private fun previousIndex(index: Int) = (index % 2).toLong()

    private fun input(index: Int, address: String, payload: ByteArray? = null) = TransactionInput(
        previousOutputTxHash = previousHash(index),
        previousOutputIndex = previousIndex(index),
        sequence = SEQUENCE
    ).apply {
        this.address = address
        lockingScriptPayload = payload
    }

    private fun apiInput(index: Int, address: String, type: String? = null) = ApiInput(
        recipient = address,
        transactionHash = previousHash(index).toReversedHex(),
        spendingTransactionHash = transactionHash.toReversedHex(),
        spendingSequence = SEQUENCE,
        scriptHex = "",
        value = 1,
        type = type,
        index = previousIndex(index)
    )

    private fun positionalApiInput(address: String) = ApiInput(
        recipient = address,
        transactionHash = "",
        spendingTransactionHash = "",
        spendingSequence = 0,
        scriptHex = "",
        value = 1
    )

    private fun response(vararg inputs: ApiInput) = FullApiTransaction(
        transaction = ApiTransaction(hash = transactionHash.toReversedHex(), date = "", time = "", fee = 0),
        inputs = inputs.toList(),
        outputs = emptyList()
    )

    private companion object {
        const val SEQUENCE = 0xfffffffdL
    }
}
