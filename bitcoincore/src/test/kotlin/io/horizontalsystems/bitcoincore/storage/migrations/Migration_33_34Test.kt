package io.horizontalsystems.bitcoincore.storage.migrations

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.horizontalsystems.bitcoincore.core.BitcoinCoreContextInitializer
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.BlockHash
import io.horizontalsystems.bitcoincore.models.BlockchainState
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.storage.BlockHeader
import io.horizontalsystems.bitcoincore.storage.CoreDatabase
import io.horizontalsystems.bitcoincore.storage.SharedRoomDatabases
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** Runs on the real database class, so Room compares the migrated schema with the entities. */
@RunWith(RobolectricTestRunner::class)
class Migration_33_34Test {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dataDir = context.filesDir.path
    private val file = File(dataDir, DB_NAME)

    // Robolectric does not run androidx.startup initializers.
    @Before
    fun setup() = BitcoinCoreContextInitializer().create(context)

    @After
    fun tearDown() {
        SharedRoomDatabases.evict(file.path)
        SQLiteDatabase.deleteDatabase(file)
    }

    @Test
    fun migrate_restoredWallet_isMarkedForCheckAndKeepsItsData() {
        val database = migrated {
            blockchainState.insert(BlockchainState(initialRestored = true))
            block.insert(partialBlock(DOWNLOADED))
            block.insert(partialBlock(QUEUED))
            blockHash.insertAll(listOf(BlockHash(QUEUED, 2)))
            transaction.insert(Transaction().apply { hash = TRANSACTION; blockHash = DOWNLOADED })
        }

        val state = requireNotNull(database.blockchainState.getState())
        assertEquals(true, state.initialRestored)
        assertEquals(0, state.pendingStopHeight)
        assertEquals(false, database.block.getBlockByHash(DOWNLOADED)?.partial)
        assertEquals(true, database.block.getBlockByHash(QUEUED)?.partial)
        assertNotNull(database.transaction.getByHash(TRANSACTION))
    }

    @Test
    fun migrate_walletThatNeverFinishedRestore_hasNoState() {
        assertNull(migrated { block.count() }.blockchainState.getState())
    }

    private fun migrated(seed: CoreDatabase.() -> Unit): CoreDatabase {
        open().apply(seed).close()
        SharedRoomDatabases.evict(file.path)
        downgradeTo33()
        return open()
    }

    private fun open() = CoreDatabase.getInstance(dataDir, DB_NAME)

    private fun downgradeTo33() = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
        it.execSQL("ALTER TABLE BlockchainState RENAME TO Current")
        it.execSQL("CREATE TABLE BlockchainState (initialRestored INTEGER, primaryKey TEXT NOT NULL, PRIMARY KEY(primaryKey))")
        it.execSQL("INSERT INTO BlockchainState SELECT initialRestored, primaryKey FROM Current")
        it.execSQL("DROP TABLE Current")
        it.version = 33
    }

    private fun partialBlock(hash: ByteArray) =
        Block(BlockHeader(1, byteArrayOf(), byteArrayOf(), 1, 1, 1, hash), 1).apply { partial = true }

    private companion object {
        const val DB_NAME = "migration-33-34"
        val DOWNLOADED = byteArrayOf(1)
        val QUEUED = byteArrayOf(2)
        val TRANSACTION = byteArrayOf(3)
    }
}
