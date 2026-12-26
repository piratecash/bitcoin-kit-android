package io.horizontalsystems.bitcoincore.managers

import io.horizontalsystems.bitcoincore.core.IStorage

class ApiSyncStateManager(
        private val storage: IStorage,
        private val restoreFromApi: Boolean
) {

    var restored: Boolean
        get() {
            if (!restoreFromApi) {
                return true
            }

            return storage.initialRestored ?: false
        }
        set(value) {
            storage.setInitialRestored(value)
        }

    /**
     * Only a completed scan raises it: a block found in any other way says nothing about the history before it.
     * A reorganization lowers it by removing the newest transactions, and an interrupted scan must not forget that.
     */
    fun stopHeight(): Int =
        minOf(storage.pendingStopHeight ?: 0, storage.downloadedTransactionsBestBlockHeight())
            .also(storage::savePendingStopHeight)

    fun onScanCompleted(scannedHeight: Int) {
        restored = true
        storage.savePendingStopHeight(scannedHeight)
    }
}
