package io.horizontalsystems.bitcoincore.storage.migrations

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

object Migration_33_34 : Migration(33, 34) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `BlockchainState` ADD COLUMN `pendingStopHeight` INTEGER")
        // Earlier versions could finish a restore without a part of its history: every wallet is scanned once more.
        connection.execSQL("UPDATE `BlockchainState` SET `pendingStopHeight` = 0")
        connection.execSQL("UPDATE `Block` SET `partial` = 0 WHERE `headerHash` NOT IN (SELECT `headerHash` FROM `BlockHash`)")
    }
}
