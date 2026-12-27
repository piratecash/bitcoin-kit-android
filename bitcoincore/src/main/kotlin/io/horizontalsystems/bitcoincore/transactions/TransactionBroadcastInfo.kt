package io.horizontalsystems.bitcoincore.transactions

data class TransactionBroadcastInfo(
    val stage: Stage,
    /** A SentTransaction row exists; null unless own outgoing [Stage.Pending] on a P2P send type. */
    val hasBroadcastRecord: Boolean?,
    val connectedPeers: Int,
    val readyPeers: Int,
    /** Null without a sender (watch-only). */
    val minPeers: Int?,
) {
    enum class Stage {
        NotFound, Pending, InNetwork, Confirmed, Invalid
    }
}

sealed interface RebroadcastResult {
    /** [recipients] is the number of peers given the INV; null when the API accepted it. */
    data class Submitted(val recipients: Int?) : RebroadcastResult

    /** Not sent now: no eligible peer or the network is paused; retries run while the network is active. */
    data object NoRecipients : RebroadcastResult

    data object InNetwork : RebroadcastResult

    data object NotPending : RebroadcastResult
}
