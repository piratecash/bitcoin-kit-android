package io.horizontalsystems.bitcoincore.storage

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import io.horizontalsystems.bitcoincore.models.Block
import io.horizontalsystems.bitcoincore.models.BlockHash
import io.horizontalsystems.bitcoincore.models.BlockHashPublicKey
import io.horizontalsystems.bitcoincore.models.BlockchainState
import io.horizontalsystems.bitcoincore.models.InvalidTransaction
import io.horizontalsystems.bitcoincore.models.OrphanBlock
import io.horizontalsystems.bitcoincore.models.PeerAddress
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.ScriptTypeConverter
import io.horizontalsystems.bitcoincore.models.SentTransaction
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.models.TransactionMetadata
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.models.TransactionTypeConverter
import io.horizontalsystems.bitcoincore.models.converters.MerkleBlockConverter
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_10_11
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_11_12
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_12_13
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_13_14
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_14_15
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_15_16
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_16_17
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_17_18
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_18_19
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_19_20
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_20_21
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_25_26
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_26_27
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_27_28
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_28_29
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_29_30
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_30_31
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_31_32
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_32_33
import io.horizontalsystems.bitcoincore.storage.migrations.Migration_33_34
import io.horizontalsystems.databasenaming.DatabaseNameResolver
import java.io.File

@Database(
    version = 34, exportSchema = false, entities = [
        BlockchainState::class,
        PeerAddress::class,
        BlockHash::class,
        BlockHashPublicKey::class,
        Block::class,
        OrphanBlock::class,
        SentTransaction::class,
        Transaction::class,
        TransactionInput::class,
        TransactionOutput::class,
        PublicKey::class,
        InvalidTransaction::class,
        TransactionMetadata::class
    ]
)
@TypeConverters(
    ScriptTypeConverter::class,
    TransactionTypeConverter::class,
    MerkleBlockConverter::class
)
abstract class CoreDatabase : RoomDatabase() {

    abstract val blockchainState: BlockchainStateDao
    abstract val peerAddress: PeerAddressDao
    abstract val blockHash: BlockHashDao
    abstract val blockHashPublicKey: BlockHashPublicKeyDao
    abstract val block: BlockDao
    abstract val orphanBlockDao: OrphanBlockDao
    abstract val sentTransaction: SentTransactionDao
    abstract val transaction: TransactionDao
    abstract val transactionMetadata: TransactionMetadataDao
    abstract val input: TransactionInputDao
    abstract val output: TransactionOutputDao
    abstract val publicKey: PublicKeyDao
    abstract val invalidTransaction: InvalidTransactionDao

    companion object {

        fun getInstance(dataDir: String, dbName: String): CoreDatabase = getInstance(dataDir, dbName, null)

        fun getInstance(
            dataDir: String,
            dbName: String,
            databaseKey: ByteArray?,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): CoreDatabase {
            val path = File(dataDir, nameResolver.resolve(dbName)).path
            return SharedRoomDatabases.getOrBuild(path, databaseKey, nameResolver) {
                coreDatabaseBuilder(path, databaseKey, nameResolver).applyCoreConfig().build()
            }
        }

        private fun RoomDatabase.Builder<CoreDatabase>.applyCoreConfig(): RoomDatabase.Builder<CoreDatabase> =
            addMigrations(
                Migration_33_34,
                Migration_32_33,
                Migration_31_32,
                Migration_30_31,
                Migration_29_30,
                Migration_28_29,
                Migration_27_28,
                Migration_26_27,
                Migration_25_26,
                Migration_20_21,
                Migration_19_20,
                Migration_18_19,
                Migration_17_18,
                Migration_16_17,
                Migration_15_16,
                Migration_14_15,
                Migration_13_14,
                Migration_12_13,
                Migration_11_12,
                Migration_10_11,
                add_rawTransaction_to_Transaction,
                add_conflictingTxHash_to_Transaction,
                add_table_InvalidTransaction,
                update_transaction_output,
                update_block_timestamp,
                add_hasTransaction_to_Block,
                add_connectionTime_to_PeerAddress,
            ).fallbackToDestructiveMigration(false)

        private val add_rawTransaction_to_Transaction = object : Migration(9, 10) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `Transaction` ADD COLUMN `rawTransaction` TEXT")
                connection.execSQL("ALTER TABLE `InvalidTransaction` ADD COLUMN `rawTransaction` TEXT")
            }
        }

        private val add_conflictingTxHash_to_Transaction = object : Migration(8, 9) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `Transaction` ADD COLUMN `conflictingTxHash` BLOB")
                connection.execSQL("ALTER TABLE `InvalidTransaction` ADD COLUMN `conflictingTxHash` BLOB")
            }
        }

        private val add_table_InvalidTransaction = object : Migration(7, 8) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("CREATE TABLE IF NOT EXISTS `InvalidTransaction` (`hash` BLOB NOT NULL, `blockHash` BLOB, `version` INTEGER NOT NULL, `lockTime` INTEGER NOT NULL, `timestamp` INTEGER NOT NULL, `order` INTEGER NOT NULL, `isMine` INTEGER NOT NULL, `isOutgoing` INTEGER NOT NULL, `segwit` INTEGER NOT NULL, `status` INTEGER NOT NULL, `serializedTxInfo` TEXT NOT NULL, PRIMARY KEY(`hash`))")
                connection.execSQL("ALTER TABLE SentTransaction ADD COLUMN sendSuccess INTEGER DEFAULT 0 NOT NULL")
                connection.execSQL("ALTER TABLE `Transaction` ADD COLUMN serializedTxInfo TEXT DEFAULT '' NOT NULL")
            }
        }

        private val update_transaction_output = object : Migration(6, 7) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE TransactionOutput ADD COLUMN `pluginId` INTEGER")
                connection.execSQL("ALTER TABLE TransactionOutput ADD COLUMN `pluginData` TEXT")
            }
        }

        private val update_block_timestamp = object : Migration(3, 4) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("UPDATE Block SET block_timestamp = 1559256184 WHERE height = 578592 AND block_timestamp = 1559277784")
            }
        }

        private val add_hasTransaction_to_Block = object : Migration(2, 3) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE Block ADD COLUMN hasTransactions INTEGER DEFAULT 0 NOT NULL")
                connection.execSQL("UPDATE Block SET hasTransactions = 1")
            }
        }

        private val add_connectionTime_to_PeerAddress = object : Migration(1, 2) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE PeerAddress ADD COLUMN connectionTime INTEGER")
            }
        }
    }
}
