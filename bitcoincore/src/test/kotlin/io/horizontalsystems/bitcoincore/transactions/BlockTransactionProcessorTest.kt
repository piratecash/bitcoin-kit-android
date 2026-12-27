package io.horizontalsystems.bitcoincore.transactions

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.bitcoincore.blocks.IBlockchainDataListener
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.ITransactionInfoConverter
import io.horizontalsystems.bitcoincore.core.PluginManager
import io.horizontalsystems.bitcoincore.core.Wallet
import io.horizontalsystems.bitcoincore.extensions.toHexString
import io.horizontalsystems.bitcoincore.managers.IIrregularOutputFinder
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionInfo
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.models.TransactionType
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.BlockHeader
import io.horizontalsystems.bitcoincore.storage.CoreDatabase
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import io.horizontalsystems.bitcoincore.storage.Storage
import io.horizontalsystems.bitcoincore.transactions.extractors.MyOutputsCache
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionExtractor
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionMetadataExtractor
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionOutputProvider
import io.horizontalsystems.bitcoincore.utils.Base58AddressConverter
import io.horizontalsystems.hdwalletkit.HDWallet
import java.security.SecureRandom
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BlockTransactionProcessorTest {

    private val wallet = Wallet(HDWallet(ByteArray(32).also { SecureRandom().nextBytes(it) }, 0, HDWallet.Purpose.BIP44), 20)
    private val knownKey = wallet.publicKey(0, 0, true)
    private val laterKey = wallet.publicKey(0, 30, false)
    private val dataListener = mock<IBlockchainDataListener>()
    private val serializedInfo = mock<TransactionInfo> { on { serialize() } doReturn "" }
    private val infoConverter = mock<ITransactionInfoConverter> { on { transactionInfo(any()) } doReturn serializedInfo }

    private val hashes = mutableMapOf<Int, ByteArray>()

    private lateinit var database: CoreDatabase
    private lateinit var storage: Storage
    private lateinit var processor: BlockTransactionProcessor

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), CoreDatabase::class.java)
            .setTransactionExecutor(Executors.newSingleThreadExecutor())
            .setQueryExecutor(Executors.newSingleThreadExecutor())
            .allowMainThreadQueries()
            .build()
        storage = Storage(database).apply { setTransactionSerializer(BaseTransactionSerializer()) }
        storage.savePublicKeys(listOf(knownKey))
        val metadataExtractor = TransactionMetadataExtractor(MyOutputsCache.create(storage), TransactionOutputProvider(storage))
        processor = BlockTransactionProcessor(
            storage,
            TransactionExtractor(Base58AddressConverter(0, 5), storage, PluginManager(), metadataExtractor, mock()),
            mock<IPublicKeyManager>(),
            mock<IIrregularOutputFinder>(),
            dataListener,
            TransactionConflictsResolver(storage),
            TransactionInvalidator(storage, infoConverter, dataListener)
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun processReceived_knownTransactionPaysToKeyDerivedLater_savesNewTypeAndFee() {
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L)))
        val spender = { transaction(SPENDER, listOf(PARENT to 0), listOf(payTo(laterKey) to 9_500L)) }
        receive(2, spender())
        assertEquals(TransactionType.Outgoing to 9_500L, typeAndAmount(SPENDER))
        database.transactionMetadata.insert(metadata(SPENDER).apply { fee = null })
        storage.savePublicKeys(listOf(laterKey))

        receive(2, spender())

        assertEquals(TransactionType.SentToSelf to 0L, typeAndAmount(SPENDER))
        assertEquals(500L, metadata(SPENDER).fee)
    }

    @Test
    fun processReceived_parentArrivesAfterSpender_spenderIsRecalculatedAndReportedWithItsOwnBlock() {
        val lateParent = transaction(LATE_PARENT, listOf(FOREIGN to 1), listOf(payTo(knownKey) to 4_000L))
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L)))
        receive(3, transaction(SPENDER, listOf(PARENT to 0, LATE_PARENT to 0), listOf(payTo(null) to 13_500L)))
        assertEquals(TransactionType.Outgoing to 10_000L, typeAndAmount(SPENDER))
        clearInvocations(dataListener)

        receive(2, lateParent)

        assertEquals(TransactionType.Outgoing to 13_500L, typeAndAmount(SPENDER))
        assertEquals(500L, metadata(SPENDER).fee)
        assertEquals(storage.getTransactionOutputs(LATE_PARENT.hash()).single().address, inputs(SPENDER).last().address)
        val updated = argumentCaptor<List<Transaction>>()
        verify(dataListener).onTransactionsUpdate(eq(emptyList()), updated.capture(), argThat { headerHash.contentEquals(blockHash(3)) })
        assertArrayEquals(SPENDER.hash(), updated.firstValue.single().hash)
    }

    @Test
    fun processReceived_blockBringsParentAndCompetingSpend_lastReportOfPendingSpenderIsInvalid() {
        val parent = transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L))
        val pending = transaction(SPENDER, listOf(PARENT to 0), listOf(payTo(knownKey) to 9_000L))
        storage.addTransaction(pending.apply { header.isMine = true })

        receive(
            1,
            parent,
            transaction(COMPETITOR, listOf(PARENT to 0), listOf(payTo(null) to 9_500L))
        )

        val updated = argumentCaptor<List<Transaction>>()
        verify(dataListener, atLeastOnce()).onTransactionsUpdate(any(), updated.capture(), anyOrNull())
        val reports = updated.allValues.flatten().filter { it.hash.contentEquals(SPENDER.hash()) }
        assertEquals(Transaction.Status.INVALID, reports.last().status)
    }

    @Test
    fun processReceived_knownTransactionWithoutLinkedOutputs_keepsItsMetadata() {
        val watched = { transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(null) to 10_000L)) }
        storage.addTransaction(watched().apply {
            metadata.type = TransactionType.Outgoing
            metadata.amount = 10_000L
        })

        receive(1, watched())

        assertEquals(TransactionType.Outgoing to 10_000L, typeAndAmount(PARENT))
    }

    @Test
    fun recalculateStoredAndReceivedAgain_rewardWhoseInputRowWentToNextReward_staysIncoming() {
        val reward = { id: Int -> reward(id, payTo(knownKey) to 1_000L, payTo(null) to 4_000L) }
        receive(1, reward(PARENT))
        receive(2, reward(LATE_PARENT))
        assertEquals(emptyList<TransactionInput>(), inputs(PARENT))

        listOf({ processor.recalculateStored(PARENT.hash(), 1) }, { receive(1, reward(PARENT)) }).forEach { process ->
            process()

            assertEquals(TransactionType.Incoming to 1_000L, typeAndAmount(PARENT))
            assertNull(metadata(PARENT).fee)
        }
    }

    @Test
    fun recalculateStoredAndReceivedAgain_oneInputRowWentToConflictingTransaction_keepsAmounts() {
        val parent = { transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 6_000L)) }
        val payment = { transaction(SPENDER, listOf(PARENT to 0, LATE_PARENT to 0), listOf(payTo(null) to 5_500L)) }
        receive(1, parent())
        receive(2, transaction(LATE_PARENT, listOf(FOREIGN to 1), listOf(payTo(knownKey) to 400L)))
        receive(3, payment())
        storage.addTransaction(transaction(COMPETITOR, listOf(LATE_PARENT to 0), listOf(payTo(null) to 300L)))
        assertEquals(1, inputs(SPENDER).size)

        listOf(
            { processor.recalculateStored(SPENDER.hash(), 3) },
            { receive(3, payment()) },
            { receive(1, parent()) }
        ).forEach { process ->
            process()

            assertEquals(TransactionType.Outgoing to 5_500L, typeAndAmount(SPENDER))
            assertEquals(900L, metadata(SPENDER).fee)
        }
    }

    @Test
    fun recalculateStoredAndReceivedAgain_inputRowOfTransferToSelfWentToConflictingTransaction_keepsFee() {
        val transfer = { transaction(SPENDER, listOf(PARENT to 0), listOf(payTo(laterKey) to 9_500L)) }
        storage.savePublicKeys(listOf(laterKey))
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L)))
        receive(2, transfer())
        storage.addTransaction(transaction(COMPETITOR, listOf(PARENT to 0), listOf(payTo(null) to 9_000L)))
        assertEquals(emptyList<TransactionInput>(), inputs(SPENDER))

        listOf({ processor.recalculateStored(SPENDER.hash(), 2) }, { receive(2, transfer()) }).forEach { process ->
            process()

            assertEquals(TransactionType.SentToSelf to 0L, typeAndAmount(SPENDER))
            assertEquals(500L, metadata(SPENDER).fee)
        }
    }

    @Test
    fun recalculateStoredAndReceivedAgain_foreignInputRowOfSharedTransactionWentToConflictingOne_keepsZeroAmount() {
        val shared = {
            transaction(SPENDER, listOf(PARENT to 0, FOREIGN to 1), listOf(payTo(laterKey) to 10_000L, payTo(null) to 2_000L))
        }
        storage.savePublicKeys(listOf(laterKey))
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L)))
        receive(2, shared())
        storage.addTransaction(transaction(COMPETITOR, listOf(FOREIGN to 1), listOf(payTo(null) to 1_000L)))
        assertEquals(1, inputs(SPENDER).size)

        listOf({ processor.recalculateStored(SPENDER.hash(), 2) }, { receive(2, shared()) }).forEach { process ->
            process()

            assertEquals(TransactionType.SentToSelf to 0L, typeAndAmount(SPENDER))
            assertNull(metadata(SPENDER).fee)
        }
    }

    @Test
    fun recalculateStored_rewardWithoutInputRowPaysToKeyDerivedLater_itsSpendingIsRecognized() {
        receive(1, reward(PARENT, payTo(knownKey) to 1_000L, payTo(laterKey) to 4_000L))
        receive(2, reward(LATE_PARENT, payTo(knownKey) to 1_000L))
        storage.savePublicKeys(listOf(laterKey))
        processor.recalculateStored(PARENT.hash(), 1)

        receive(3, transaction(SPENDER, listOf(PARENT to 1), listOf(payTo(null) to 3_900L)))

        assertEquals(TransactionType.Outgoing to 3_900L, typeAndAmount(SPENDER))
    }

    /** A special transaction of DASH arrives in a wrapper whose metadata is not set. */
    @Test
    fun processReceived_foreignTransactionWithoutMetadata_doesNotStopTheOthers() {
        val foreign = transaction(COMPETITOR, listOf(FOREIGN to 1), listOf(payTo(null) to 1_000L))
        val withoutMetadata = FullTransaction(foreign.header, foreign.inputs, foreign.outputs, forceHashUpdate = false)

        // Independent transactions are processed from the last one.
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L)), withoutMetadata)

        assertEquals(TransactionType.Incoming to 10_000L, typeAndAmount(PARENT))
        assertNull(storage.getTransaction(COMPETITOR.hash()))
    }

    @Test
    fun recalculateStored_outputPaysToKeyDerivedLater_updatesTransactionAndItsSpender() {
        storeParentWithUnlinkedOutputAndSpender()

        assertTrue(processor.recalculateStored(PARENT.hash(), 1))

        assertEquals(TransactionType.Incoming to 15_000L, typeAndAmount(PARENT))
        assertEquals(TransactionType.Outgoing to 14_500L, typeAndAmount(SPENDER))
    }

    @Test
    fun recalculateStored_unconfirmedSpenderReturnsChangeToKeyDerivedLater_keepsAmountAndLinksChange() {
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L, payTo(laterKey) to 4_000L)))
        val pending = transaction(SPENDER, listOf(PARENT to 0, PARENT to 1), listOf(payTo(null) to 10_000L, payTo(laterKey) to 3_500L))
        storage.addTransaction(pending.apply {
            metadata.type = TransactionType.Outgoing
            metadata.amount = 10_000L
        })
        storage.savePublicKeys(listOf(laterKey))

        processor.recalculateStored(PARENT.hash(), 1)

        assertEquals(TransactionType.Outgoing to 10_000L, typeAndAmount(SPENDER))
        assertEquals(500L, metadata(SPENDER).fee)
        assertEquals(listOf(null, laterKey.path), storage.getTransactionOutputs(SPENDER.hash()).map { it.publicKeyPath })
    }

    @Test
    fun updateTransactions_inputTakenOverByReplacementMeanwhile_staysWithReplacement() {
        storeParentWithUnlinkedOutputAndSpender()
        val readBefore = requireNotNull(storage.getFullTransaction(SPENDER.hash()))
        storage.addTransaction(transaction(COMPETITOR, listOf(PARENT to 0), listOf(payTo(null) to 9_000L)))

        storage.updateTransactions(listOf(readBefore))

        assertEquals(listOf(0L), inputs(COMPETITOR).map { it.previousOutputIndex })
        assertEquals(listOf(1L), inputs(SPENDER).map { it.previousOutputIndex })
    }

    @Test
    fun recalculateStored_writeOfSpenderFails_leavesBothAsTheyWere() {
        storeParentWithUnlinkedOutputAndSpender()
        val spenderHash = SPENDER.hash().toHexString()
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER failOnSpender BEFORE INSERT ON TransactionMetadata WHEN hex(NEW.transactionHash) = upper('$spenderHash')
            BEGIN SELECT RAISE(ABORT, 'disk is full'); END
            """
        )

        val error = assertThrows(Exception::class.java) { processor.recalculateStored(PARENT.hash(), 1) }

        assertTrue(error.message.orEmpty().contains("disk is full"))
        assertEquals(TransactionType.Incoming to 10_000L, typeAndAmount(PARENT))
        assertEquals(listOf(knownKey.path, null), storage.getTransactionOutputs(PARENT.hash()).map { it.publicKeyPath })
        assertEquals(TransactionType.Outgoing to 10_000L, typeAndAmount(SPENDER))
        verifyNoInteractions(dataListener)
    }

    @Test
    fun recalculateStored_inputAddressesFromApi_areKept() {
        // The first parent is stored but its script has no address, the second is unknown and the script of the
        // input alone gives an address of another type.
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L, NON_STANDARD_SCRIPT to 1_000L)))
        receive(2, transaction(SPENDER, listOf(PARENT to 1, FOREIGN to 1), listOf(payTo(knownKey) to 700L, payTo(laterKey) to 200L), SCRIPT_WITH_PUBLIC_KEY))
        inputs(SPENDER).forEachIndexed { index, input -> database.input.update(input.apply { address = "from-api-$index" }) }
        storage.savePublicKeys(listOf(laterKey))

        processor.recalculateStored(SPENDER.hash(), 2)

        assertEquals(TransactionType.Incoming to 900L, typeAndAmount(SPENDER))
        assertEquals(listOf("from-api-0", "from-api-1"), inputs(SPENDER).map { it.address })
    }

    @Test
    fun recalculateStored_nothingToChange_writesAndReportsNothing() {
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L)))
        clearInvocations(dataListener)
        val writtenRows = writtenRows()

        assertTrue(processor.recalculateStored(PARENT.hash(), 1))

        assertEquals(writtenRows, writtenRows())
        verifyNoInteractions(dataListener)
    }

    @Test
    fun recalculateStored_unknownOrUnconfirmed_returnsFalse() {
        storage.addTransaction(transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L)))

        assertFalse(processor.recalculateStored(PARENT.hash(), 1))
        assertFalse(processor.recalculateStored(SPENDER.hash(), 2))
    }

    private fun storeParentWithUnlinkedOutputAndSpender() {
        receive(1, transaction(PARENT, listOf(FOREIGN to 0), listOf(payTo(knownKey) to 10_000L, payTo(laterKey) to 5_000L)))
        receive(2, transaction(SPENDER, listOf(PARENT to 0, PARENT to 1), listOf(payTo(null) to 14_500L)))
        storage.savePublicKeys(listOf(laterKey))
        clearInvocations(dataListener)
    }

    private fun receive(height: Int, vararg transactions: FullTransaction) {
        val hash = blockHash(height)
        val block = storage.getBlock(hash)
            ?: Block(BlockHeader(1, byteArrayOf(), byteArrayOf(), height.toLong(), 1, 1, hash), height).also(storage::addBlock)
        processor.processReceived(transactions.toList(), block, true)
    }

    private fun transaction(
        id: Int,
        spent: List<Pair<Int, Int>>,
        outputs: List<Pair<ByteArray, Long>>,
        signatureScript: ByteArray = byteArrayOf()
    ) = remember(id, fullTransaction(spent.map { (parent, index) -> parent.hash() to index.toLong() }, outputs, signatureScript))

    private fun reward(id: Int, vararg outputs: Pair<ByteArray, Long>) =
        remember(id, fullTransaction(listOf(COINBASE), outputs.toList(), signatureScript = byteArrayOf(id.toByte())))

    private fun remember(id: Int, transaction: FullTransaction) = transaction.also { hashes[id] = it.header.hash }

    /** Real only for a transaction that has been created, so a parent goes before its spender. */
    private fun Int.hash() = hashes[this] ?: ByteArray(32) { (this + it).toByte() }
    private fun blockHash(height: Int) = (100 + height).hash()
    private fun writtenRows() = database.openHelper.writableDatabase.query("SELECT total_changes()").use {
        it.moveToFirst()
        it.getLong(0)
    }
    private fun metadata(id: Int) = database.transactionMetadata.getTransactionMetadata(listOf(id.hash())).single()
    private fun typeAndAmount(id: Int) = metadata(id).run { type to amount }
    private fun inputs(id: Int) = storage.getTransactionInputs(id.hash())
    private fun Storage.getTransactionOutputs(hash: ByteArray) = getTransactionOutputs(Transaction().apply { this.hash = hash })

    private companion object {
        const val FOREIGN = 1
        const val PARENT = 2
        const val LATE_PARENT = 3
        const val SPENDER = 4
        const val COMPETITOR = 5
        val COINBASE = ByteArray(32) to 0xffffffffL
        val NON_STANDARD_SCRIPT = byteArrayOf(0x51)

        /** Push of a 71-byte signature and of a 33-byte public key. */
        val SCRIPT_WITH_PUBLIC_KEY = byteArrayOf(71) + ByteArray(71) { 1 } + byteArrayOf(33) + ByteArray(33) { 2 }
    }
}

internal fun fullTransaction(
    spent: List<Pair<ByteArray, Long>>,
    outputs: List<Pair<ByteArray, Long>>,
    signatureScript: ByteArray = byteArrayOf()
) = FullTransaction(
    Transaction(),
    spent.map { (parentHash, index) ->
        TransactionInput(parentHash, index, signatureScript, 0xffffffff)
    },
    outputs.mapIndexed { index, (script, value) ->
        TransactionOutput(value, index, script)
    }
)

/** Without a key it goes to somebody else. */
internal fun payTo(key: PublicKey?) = byteArrayOf(0x76, 0xa9.toByte(), 20) +
    (key?.publicKeyHash ?: ByteArray(20) { 7 }) + byteArrayOf(0x88.toByte(), 0xac.toByte())
