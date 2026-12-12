package io.horizontalsystems.bitcoincore

import io.horizontalsystems.bitcoincore.core.IPluginData
import io.horizontalsystems.bitcoincore.messages.MessageSignatureFormat
import io.horizontalsystems.bitcoincore.models.BitcoinPaymentData
import io.horizontalsystems.bitcoincore.models.BitcoinSendInfo
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.RawTransactionBroadcastResult
import io.horizontalsystems.bitcoincore.models.TransactionDataSortType
import io.horizontalsystems.bitcoincore.models.TransactionFilterType
import io.horizontalsystems.bitcoincore.models.TransactionInfo
import io.horizontalsystems.bitcoincore.models.UsedAddress
import io.horizontalsystems.bitcoincore.network.BitcoinNetworkErrorListener
import io.horizontalsystems.bitcoincore.network.Network
import io.horizontalsystems.bitcoincore.network.NetworkErrorListenerHolder
import io.horizontalsystems.bitcoincore.rbf.ReplacementTransaction
import io.horizontalsystems.bitcoincore.rbf.ReplacementTransactionInfo
import io.horizontalsystems.bitcoincore.rbf.ReplacementType
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.storage.UnspentOutputInfo
import io.horizontalsystems.bitcoincore.storage.UtxoFilters
import io.horizontalsystems.bitcoincore.transactions.RebroadcastResult
import io.horizontalsystems.bitcoincore.transactions.TransactionBroadcastInfo
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import io.reactivex.Maybe
import io.reactivex.Single

abstract class AbstractKit {

    protected abstract var bitcoinCore: BitcoinCore
    protected abstract var network: Network

    /**
     * Shared holder for the passive network-error observer. Threaded into every API
     * provider at construction time; the app installs the actual listener AFTER the
     * kit is built via [networkErrorListener] (same pattern as the existing listener).
     */
    val networkErrorHolder = NetworkErrorListenerHolder()

    var networkErrorListener: BitcoinNetworkErrorListener?
        get() = networkErrorHolder.listener
        set(value) {
            networkErrorHolder.listener = value
        }

    fun getUnspentOutputs(filters: UtxoFilters): List<UnspentOutputInfo> {
        return bitcoinCore.getUnspentOutputs(filters)
    }

    val balance
        get() = bitcoinCore.balance

    val lastBlockInfo
        get() = bitcoinCore.lastBlockInfo

    val networkName: String
        get() = network.javaClass.simpleName

    val syncState get() = bitcoinCore.syncState

    val watchAccount: Boolean
        get() = bitcoinCore.watchAccount

    open fun start() {
        bitcoinCore.start()
    }

    open fun pauseNetwork() {
        bitcoinCore.pauseNetwork()
    }

    open val isNetworkPaused: Boolean
        get() = bitcoinCore.isNetworkPaused

    open fun stop() {
        bitcoinCore.stop()
    }

    open fun dispose() {
        bitcoinCore.dispose()
    }

    open fun refresh() {
        bitcoinCore.refresh()
    }

    fun onEnterForeground() {
        bitcoinCore.onEnterForeground()
    }

    fun onEnterBackground() {
        bitcoinCore.onEnterBackground()
    }

    fun transactions(
        fromUid: String? = null,
        type: TransactionFilterType? = null,
        limit: Int? = null,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): Single<List<TransactionInfo>> {
        return bitcoinCore.transactions(fromUid, type, limit, sinceTimestamp, untilTimestamp)
    }

    fun oldestTransactionTimestamp(type: TransactionFilterType? = null): Maybe<Long> {
        return bitcoinCore.oldestTransactionTimestamp(type)
    }

    fun getTransaction(hash: String): TransactionInfo? {
        return bitcoinCore.getTransaction(hash)
    }

    fun sendInfo(
        value: Long,
        address: String? = null,
        memo: String?,
        senderPay: Boolean = true,
        feeRate: Int,
        unspentOutputs: List<UnspentOutputInfo>?,
        pluginData: Map<Byte, IPluginData> = mapOf(),
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): BitcoinSendInfo {
        return bitcoinCore.sendInfo(
            value = value,
            address = address,
            memo = memo,
            senderPay = senderPay,
            feeRate = feeRate,
            unspentOutputs = unspentOutputs,
            pluginData = pluginData,
            changeToFirstInput = changeToFirstInput,
            filters = filters,
        )
    }

    suspend fun send(
        address: String,
        memo: String?,
        value: Long,
        senderPay: Boolean = true,
        feeRate: Int,
        sortType: TransactionDataSortType,
        unspentOutputs: List<UnspentOutputInfo>? = null,
        pluginData: Map<Byte, IPluginData> = mapOf(),
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters,
    ): FullTransaction {
        return bitcoinCore.send(
            address,
            memo,
            value,
            senderPay,
            feeRate,
            sortType,
            unspentOutputs,
            pluginData,
            rbfEnabled,
            changeToFirstInput,
            filters,
        )
    }

    suspend fun createSignedTransaction(
        address: String,
        memo: String?,
        value: Long,
        senderPay: Boolean = true,
        feeRate: Int,
        sortType: TransactionDataSortType,
        unspentOutputs: List<UnspentOutputInfo>? = null,
        pluginData: Map<Byte, IPluginData> = mapOf(),
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters,
    ): FullTransaction {
        return bitcoinCore.createSignedTransaction(
            address,
            memo,
            value,
            senderPay,
            feeRate,
            sortType,
            unspentOutputs,
            pluginData,
            rbfEnabled,
            changeToFirstInput,
            filters,
        )
    }

    suspend fun send(
        address: String,
        memo: String?,
        value: Long,
        senderPay: Boolean = true,
        feeRate: Int,
        sortType: TransactionDataSortType,
        pluginData: Map<Byte, IPluginData> = mapOf(),
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters,
    ): FullTransaction {
        return bitcoinCore.send(
            address,
            memo,
            value,
            senderPay,
            feeRate,
            sortType,
            null,
            pluginData,
            rbfEnabled,
            changeToFirstInput,
            filters,
        )
    }

    suspend fun send(
        hash: ByteArray,
        memo: String?,
        scriptType: ScriptType,
        value: Long,
        senderPay: Boolean = true,
        feeRate: Int,
        sortType: TransactionDataSortType,
        unspentOutputs: List<UnspentOutputInfo>? = null,
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters,
    ): FullTransaction {
        return bitcoinCore.send(
            hash,
            memo,
            scriptType,
            value,
            senderPay,
            feeRate,
            sortType,
            unspentOutputs,
            rbfEnabled,
            changeToFirstInput,
            filters,
        )
    }

    suspend fun send(
        hash: ByteArray,
        memo: String?,
        scriptType: ScriptType,
        value: Long,
        senderPay: Boolean = true,
        feeRate: Int,
        sortType: TransactionDataSortType,
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters,
    ): FullTransaction {
        return bitcoinCore.send(
            hash,
            memo,
            scriptType,
            value,
            senderPay,
            feeRate,
            sortType,
            null,
            rbfEnabled,
            changeToFirstInput,
            filters,
        )
    }

    suspend fun redeem(unspentOutput: UnspentOutput, address: String, memo: String?, feeRate: Int, sortType: TransactionDataSortType, rbfEnabled: Boolean): FullTransaction {
        return bitcoinCore.redeem(unspentOutput, address, memo, feeRate, sortType, rbfEnabled)
    }

    suspend fun signMessage(address: String, message: String, format: MessageSignatureFormat): String {
        return bitcoinCore.signMessage(address, message, format)
    }

    fun receiveAddress(): String {
        return bitcoinCore.receiveAddress()
    }

    fun usedAddresses(change: Boolean): List<UsedAddress> {
        return bitcoinCore.usedAddresses(change)
    }

    fun receivePublicKey(): PublicKey {
        return bitcoinCore.receivePublicKey()
    }

    fun changePublicKey(): PublicKey {
        return bitcoinCore.changePublicKey()
    }

    fun validateAddress(address: String, pluginData: Map<Byte, IPluginData>) {
        bitcoinCore.validateAddress(address, pluginData)
    }

    fun parsePaymentAddress(paymentAddress: String): BitcoinPaymentData {
        return bitcoinCore.parsePaymentAddress(paymentAddress)
    }

    fun showDebugInfo() {
        bitcoinCore.showDebugInfo()
    }

    fun statusInfo(): Map<String, Any> {
        return bitcoinCore.statusInfo()
    }

    fun getPublicKeyByPath(path: String): PublicKey {
        return bitcoinCore.getPublicKeyByPath(path)
    }

    fun watchTransaction(filter: TransactionFilter, listener: WatchedTransactionManager.Listener) {
        bitcoinCore.watchTransaction(filter, listener)
    }

    fun maximumSpendableValue(
        address: String?,
        memo: String?,
        feeRate: Int,
        unspentOutputInfos: List<UnspentOutputInfo>?,
        pluginData: Map<Byte, IPluginData>,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): Long {
        return bitcoinCore.maximumSpendableValue(
            address,
            memo,
            feeRate,
            unspentOutputInfos,
            pluginData,
            changeToFirstInput,
            filters,
        )
    }

    fun minimumSpendableValue(address: String?): Int {
        return bitcoinCore.minimumSpendableValue(address)
    }

    fun getRawTransaction(transactionHash: String): String? {
        return bitcoinCore.getRawTransaction(transactionHash)
    }

    fun serializeTransaction(transaction: FullTransaction): ByteArray {
        return bitcoinCore.serializeTransaction(transaction)
    }

    suspend fun broadcastRawTransaction(rawTransactionHex: String): RawTransactionBroadcastResult {
        return bitcoinCore.broadcastRawTransaction(rawTransactionHex)
    }

    fun transactionBroadcastInfo(transactionHash: String): TransactionBroadcastInfo {
        return bitcoinCore.transactionBroadcastInfo(transactionHash)
    }

    suspend fun rebroadcastTransaction(transactionHash: String): RebroadcastResult {
        return bitcoinCore.rebroadcastTransaction(transactionHash)
    }

    fun speedUpTransaction(
        transactionHash: String,
        minFee: Long
    ): ReplacementTransaction {
        return bitcoinCore.replacementTransaction(
            transactionHash,
            minFee,
            ReplacementType.SpeedUp
        )
    }

    fun cancelTransaction(
        transactionHash: String,
        minFee: Long
    ): ReplacementTransaction {
        val publicKey = bitcoinCore.receivePublicKey()
        val address = bitcoinCore.address(publicKey)
        return bitcoinCore.replacementTransaction(
            transactionHash,
            minFee,
            ReplacementType.Cancel(address, publicKey)
        )
    }

    suspend fun send(replacementTransaction: ReplacementTransaction): FullTransaction {
        return bitcoinCore.send(replacementTransaction)
    }

    fun speedUpTransactionInfo(transactionHash: String): ReplacementTransactionInfo? {
        return bitcoinCore.replacementTransactionInfo(
            transactionHash,
            ReplacementType.SpeedUp
        )
    }

    fun cancelTransactionInfo(transactionHash: String): ReplacementTransactionInfo? {
        val receivePublicKey = bitcoinCore.receivePublicKey()
        val address = bitcoinCore.address(receivePublicKey)
        val type = ReplacementType.Cancel(address, receivePublicKey)
        return bitcoinCore.replacementTransactionInfo(transactionHash, type)
    }

    fun getTransactionsInSendQueue(): List<ByteArray> {
        return bitcoinCore.getTransactionsInSendQueue()
    }

}
