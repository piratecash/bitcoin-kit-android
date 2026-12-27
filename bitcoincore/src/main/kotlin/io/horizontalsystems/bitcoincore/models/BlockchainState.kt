package io.horizontalsystems.bitcoincore.models

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity
data class BlockchainState(
    var initialRestored: Boolean?,
    /** Stop height of the next API scan. */
    var pendingStopHeight: Int? = null
) {

    @PrimaryKey
    var primaryKey: String = "primary-key"

}
