package io.horizontalsystems.bitcoincore

import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairApi
import io.horizontalsystems.bitcoincore.blocks.IPeerSyncListener
import io.horizontalsystems.bitcoincore.core.AccountWallet
import io.horizontalsystems.bitcoincore.core.DataProvider
import io.horizontalsystems.bitcoincore.core.IConnectionManager
import io.horizontalsystems.bitcoincore.core.IInitialDownload
import io.horizontalsystems.bitcoincore.core.IKitStateListener
import io.horizontalsystems.bitcoincore.core.IPluginData
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.core.PluginManager
import io.horizontalsystems.bitcoincore.core.Wallet
import io.horizontalsystems.bitcoincore.core.WatchAccountWallet
import io.horizontalsystems.bitcoincore.core.description
import io.horizontalsystems.bitcoincore.core.scriptType
import io.horizontalsystems.bitcoincore.extensions.hexToByteArray
import io.horizontalsystems.bitcoincore.extensions.toHexString
import io.horizontalsystems.bitcoincore.managers.BloomFilterManager
import io.horizontalsystems.bitcoincore.managers.IBloomFilterProvider
import io.horizontalsystems.bitcoincore.managers.IRestoreKeyConverter
import io.horizontalsystems.bitcoincore.managers.IUnspentOutputSelector
import io.horizontalsystems.bitcoincore.managers.RestoreKeyConverterChain
import io.horizontalsystems.bitcoincore.managers.SyncManager
import io.horizontalsystems.bitcoincore.managers.UnspentOutputSelectorChain
import io.horizontalsystems.bitcoincore.messages.MessageSignatureFormat
import io.horizontalsystems.bitcoincore.messages.MessageSigner
import io.horizontalsystems.bitcoincore.models.Address
import io.horizontalsystems.bitcoincore.models.requireSendable
import io.horizontalsystems.bitcoincore.models.BalanceInfo
import io.horizontalsystems.bitcoincore.models.BitcoinPaymentData
import io.horizontalsystems.bitcoincore.models.BitcoinSendInfo
import io.horizontalsystems.bitcoincore.models.BlockInfo
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.RawTransactionBroadcastResult
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionDataSortType
import io.horizontalsystems.bitcoincore.models.TransactionFilterType
import io.horizontalsystems.bitcoincore.models.TransactionInfo
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.models.UsedAddress
import io.horizontalsystems.bitcoincore.network.Network
import io.horizontalsystems.bitcoincore.network.messages.IMessageParser
import io.horizontalsystems.bitcoincore.network.messages.IMessageSerializer
import io.horizontalsystems.bitcoincore.network.messages.NetworkMessageParser
import io.horizontalsystems.bitcoincore.network.messages.NetworkMessageSerializer
import io.horizontalsystems.bitcoincore.network.peer.IInventoryItemsHandler
import io.horizontalsystems.bitcoincore.network.peer.IPeerTaskHandler
import io.horizontalsystems.bitcoincore.network.peer.InventoryItemsHandlerChain
import io.horizontalsystems.bitcoincore.network.peer.PeerGroup
import io.horizontalsystems.bitcoincore.network.peer.PeerManager
import io.horizontalsystems.bitcoincore.network.peer.PeerTaskHandlerChain
import io.horizontalsystems.bitcoincore.network.peer.closePeerScopedResources
import io.horizontalsystems.bitcoincore.rbf.ReplacementTransaction
import io.horizontalsystems.bitcoincore.rbf.ReplacementTransactionBuilder
import io.horizontalsystems.bitcoincore.rbf.ReplacementTransactionInfo
import io.horizontalsystems.bitcoincore.rbf.ReplacementType
import io.horizontalsystems.bitcoincore.storage.FullTransaction
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.storage.UnspentOutputInfo
import io.horizontalsystems.bitcoincore.storage.UtxoFilters
import io.horizontalsystems.bitcoincore.transactions.AddressExtractor
import io.horizontalsystems.bitcoincore.transactions.RebroadcastResult
import io.horizontalsystems.bitcoincore.transactions.TransactionBroadcastInfo
import io.horizontalsystems.bitcoincore.transactions.TransactionCreator
import io.horizontalsystems.bitcoincore.transactions.TransactionFeeCalculator
import io.horizontalsystems.bitcoincore.transactions.TransactionSender
import io.horizontalsystems.bitcoincore.transactions.TransactionSyncer
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import io.horizontalsystems.bitcoincore.utils.AddressConverterChain
import io.horizontalsystems.bitcoincore.utils.DirectExecutor
import io.horizontalsystems.bitcoincore.utils.IAddressConverter
import io.horizontalsystems.bitcoincore.utils.PaymentAddressParser
import io.horizontalsystems.hdwalletkit.HDExtendedKey
import io.horizontalsystems.hdwalletkit.HDWallet
import io.horizontalsystems.hdwalletkit.HDWallet.Purpose
import io.horizontalsystems.hdwalletkit.HDWalletAccount
import io.horizontalsystems.hdwalletkit.HDWalletAccountWatch
import io.reactivex.Maybe
import io.reactivex.Single
import java.util.Date
import java.util.concurrent.Executor
import kotlin.math.max
import kotlin.math.roundToInt

class BitcoinCore(
    private val storage: IStorage,
    private val dataProvider: DataProvider,
    private val addressExtractor: AddressExtractor,
    private val publicKeyManager: IPublicKeyManager,
    private val addressConverter: AddressConverterChain,
    private val restoreKeyConverterChain: RestoreKeyConverterChain,
    private val transactionCreator: TransactionCreator?,
    private val transactionFeeCalculator: TransactionFeeCalculator?,
    private val replacementTransactionBuilder: ReplacementTransactionBuilder?,
    private val paymentAddressParser: PaymentAddressParser,
    private val syncManager: SyncManager,
    private val purpose: Purpose,
    private var peerManager: PeerManager,
    private val dustCalculator: DustCalculator?,
    private val pluginManager: PluginManager,
    private val connectionManager: IConnectionManager
) : IKitStateListener, DataProvider.Listener {

    interface Listener {
        fun onTransactionsUpdate(inserted: List<TransactionInfo>, updated: List<TransactionInfo>) = Unit
        fun onTransactionsDelete(hashes: List<String>) = Unit
        fun onBalanceUpdate(balance: BalanceInfo) = Unit
        fun onLastBlockInfoUpdate(blockInfo: BlockInfo) = Unit
        fun onKitStateUpdate(state: KitState) = Unit
    }

    // START: Extending
    lateinit var peerGroup: PeerGroup
    lateinit var transactionSyncer: TransactionSyncer
    lateinit var networkMessageParser: NetworkMessageParser
    lateinit var networkMessageSerializer: NetworkMessageSerializer
    lateinit var initialDownload: IInitialDownload
    lateinit var unspentOutputSelector: UnspentOutputSelectorChain
    lateinit var watchedTransactionManager: WatchedTransactionManager
    lateinit var bloomFilterManager: BloomFilterManager
    internal lateinit var messageSigner: MessageSigner
    var transactionSender: TransactionSender? = null
    var isShared = false

    @Volatile
    private var networkPaused = false

    private val registeredPeerGroupListeners = java.util.concurrent.CopyOnWriteArrayList<PeerGroup.Listener>()
    private val registeredBloomFilterProviders = java.util.concurrent.CopyOnWriteArrayList<IBloomFilterProvider>()
    private var unregisteredFromSharedGroup = false

    val inventoryItemsHandlerChain = InventoryItemsHandlerChain()
    val peerTaskHandlerChain = PeerTaskHandlerChain()

    fun addPeerSyncListener(peerSyncListener: IPeerSyncListener): BitcoinCore {
        initialDownload.addPeerSyncListener(peerSyncListener)
        return this
    }

    fun addRestoreKeyConverter(keyConverter: IRestoreKeyConverter) {
        restoreKeyConverterChain.add(keyConverter)
    }

    fun addMessageParser(messageParser: IMessageParser): BitcoinCore {
        networkMessageParser.add(messageParser)
        return this
    }

    fun addMessageSerializer(messageSerializer: IMessageSerializer): BitcoinCore {
        networkMessageSerializer.add(messageSerializer)
        return this
    }

    fun addInventoryItemsHandler(handler: IInventoryItemsHandler) {
        inventoryItemsHandlerChain.addHandler(handler)
    }

    fun addPeerTaskHandler(handler: IPeerTaskHandler) {
        peerTaskHandlerChain.addHandler(handler)
    }

    fun addPeerGroupListener(listener: PeerGroup.Listener) {
        registeredPeerGroupListeners.add(listener)
        peerGroup.addPeerGroupListener(listener)
    }

    fun addBloomFilterProvider(provider: IBloomFilterProvider) {
        registeredBloomFilterProviders.add(provider)
        bloomFilterManager.addBloomFilterProvider(provider)
    }

    fun prependUnspentOutputSelector(selector: IUnspentOutputSelector) {
        unspentOutputSelector.prependSelector(selector)
    }

    fun prependAddressConverter(converter: IAddressConverter) {
        addressConverter.prependConverter(converter)
    }

    // END: Extending

    var listenerExecutor: Executor = DirectExecutor()

    //  DataProvider getters
    val balance get() = dataProvider.balance
    val lastBlockInfo get() = dataProvider.lastBlockInfo
    val syncState get() = syncManager.syncState

    var listener: Listener? = null

    val watchAccount: Boolean
        get() = transactionCreator == null

    val isNetworkPaused: Boolean
        get() = networkPaused

    fun getUnspentOutputs(filters: UtxoFilters): List<UnspentOutputInfo> {
        return unspentOutputSelector.getAllSpendable(filters).map {
            UnspentOutputInfo.fromUnspentOutput(it)
        }
    }

    fun getTransactionsInSendQueue(): List<ByteArray> {
        return storage.getSentTransactionHashes()
    }

    //
    // API methods
    //
    fun start() {
        networkPaused = false
        addressExtractor.start()
        transactionSender?.resumeNetwork()
        syncManager.start()
    }

    /**
     * Stops every network activity but keeps the kit usable for local reads:
     * unlike [stop] it does not unregister from the shared peer group.
     * Resume with [start].
     */
    fun pauseNetwork() {
        networkPaused = true
        addressExtractor.stop()
        // The sender runs its own retry timer, which syncManager.stop() does not reach.
        transactionSender?.pauseNetwork()
        syncManager.stop()
    }

    fun stop() {
        addressExtractor.stop()
        // The sender runs its own retry timer, which syncManager.stop() does not reach; start() resumes it.
        transactionSender?.pauseNetwork()
        syncManager.stop()

        // Snapshot the kit's listeners BEFORE detaching them so we still know
        // what to close after unregister clears the collection. Detach first
        // and close second: this narrows the window where the shared
        // PeerGroup can still dispatch a callback into a listener we are
        // about to tear down. close() on each AutoCloseable listener is
        // idempotent — for non-shared kits Listener.onStop() during
        // syncManager.stop() already released the resources; for shared kits
        // super.stop() may not have run (refcount > 0), so this is the only
        // path that guarantees teardown for non-last kits.
        val peerScopedListeners = registeredPeerGroupListeners.toList()
        if (isShared) {
            unregisterFromSharedGroup()
        }
        closePeerScopedResources(peerScopedListeners)
    }

    /**
     * Final teardown. [dataProvider] is cleared only here: its balance subscription cannot be
     * recreated, so clearing it in [stop] would leave the balance frozen after a restart.
     */
    fun dispose() {
        stop()
        dataProvider.clear()
    }

    @Synchronized
    private fun unregisterFromSharedGroup() {
        if (unregisteredFromSharedGroup) return
        unregisteredFromSharedGroup = true

        peerGroup.removePeerTaskHandler(peerTaskHandlerChain)
        peerGroup.removeInventoryItemsHandler(inventoryItemsHandlerChain)
        registeredPeerGroupListeners.forEach { peerGroup.removePeerGroupListener(it) }
        registeredPeerGroupListeners.clear()
        registeredBloomFilterProviders.forEach { bloomFilterManager.removeBloomFilterProvider(it) }
        registeredBloomFilterProviders.clear()
        bloomFilterManager.regenerateBloomFilter()
    }

    fun refresh() {
        start()
    }

    fun onEnterForeground() {
        connectionManager.onEnterForeground()
    }

    fun onEnterBackground() {
        connectionManager.onEnterBackground()
    }

    fun transactions(
        fromUid: String? = null,
        type: TransactionFilterType? = null,
        limit: Int? = null,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null
    ): Single<List<TransactionInfo>> {
        return dataProvider.transactions(fromUid, type, limit, sinceTimestamp, untilTimestamp)
            .doOnSuccess { updateInputAddressesIfNeed(it) }
    }

    fun oldestTransactionTimestamp(type: TransactionFilterType?): Maybe<Long> {
        return dataProvider.oldestTransactionTimestamp(type)
    }

    private fun updateInputAddressesIfNeed(transactions: List<TransactionInfo>) {
        // AddressExtractor raises its own scope, so a paused kit would still reach the API from here.
        if (networkPaused) return

        addressExtractor.requestInputsByHash(transactions.map { it.transactionHash.hexToByteArray().reversedArray() })
    }

    fun sendInfo(
        value: Long,
        address: String? = null,
        memo: String?,
        senderPay: Boolean = true,
        feeRate: FeeRate,
        unspentOutputs: List<UnspentOutputInfo>?,
        pluginData: Map<Byte, IPluginData>,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): BitcoinSendInfo {
        val outputs = unspentOutputs?.let { getOutputsFromInfos(it, filters) }
        return transactionFeeCalculator?.sendInfo(
            value = value,
            feeRate = feeRate,
            senderPay = senderPay,
            toAddress = address,
            memo = memo,
            unspentOutputs = outputs,
            pluginData = pluginData,
            changeToFirstInput = changeToFirstInput,
            filters = filters,
        ) ?: throw CoreError.ReadOnlyCore
    }

    suspend fun send(
        address: String,
        memo: String?,
        value: Long,
        senderPay: Boolean = true,
        feeRate: FeeRate,
        sortType: TransactionDataSortType,
        unspentOutputs: List<UnspentOutputInfo>?,
        pluginData: Map<Byte, IPluginData>,
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): FullTransaction {
        val outputs = unspentOutputs?.let { getOutputsFromInfos(it, filters) }
        return transactionCreator?.create(
            toAddress = address,
            memo = memo,
            value = value,
            feeRate = feeRate,
            senderPay = senderPay,
            sortType = sortType,
            unspentOutputs = outputs,
            pluginData = pluginData,
            rbfEnabled = rbfEnabled,
            changeToFirstInput = changeToFirstInput,
            filters = filters,
        ) ?: throw CoreError.ReadOnlyCore
    }

    suspend fun createSignedTransaction(
        address: String,
        memo: String?,
        value: Long,
        senderPay: Boolean = true,
        feeRate: FeeRate,
        sortType: TransactionDataSortType,
        unspentOutputs: List<UnspentOutputInfo>?,
        pluginData: Map<Byte, IPluginData>,
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): FullTransaction {
        val outputs = unspentOutputs?.let { getOutputsFromInfos(it, filters) }
        return transactionCreator?.createSigned(
            toAddress = address,
            memo = memo,
            value = value,
            feeRate = feeRate,
            senderPay = senderPay,
            sortType = sortType,
            unspentOutputs = outputs,
            pluginData = pluginData,
            rbfEnabled = rbfEnabled,
            changeToFirstInput = changeToFirstInput,
            filters = filters,
        ) ?: throw CoreError.ReadOnlyCore
    }

    suspend fun send(
        hash: ByteArray,
        memo: String?,
        scriptType: ScriptType,
        value: Long,
        senderPay: Boolean = true,
        feeRate: FeeRate,
        sortType: TransactionDataSortType,
        unspentOutputs: List<UnspentOutputInfo>?,
        rbfEnabled: Boolean,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): FullTransaction {
        val address = addressConverter.convert(hash, scriptType)
        val outputs = unspentOutputs?.let { getOutputsFromInfos(it, filters) }
        return transactionCreator?.create(
            toAddress = address.stringValue,
            memo = memo,
            value = value,
            feeRate = feeRate,
            senderPay = senderPay,
            sortType = sortType,
            unspentOutputs = outputs,
            pluginData = mapOf(),
            rbfEnabled = rbfEnabled,
            changeToFirstInput = changeToFirstInput,
            filters = filters,
        ) ?: throw CoreError.ReadOnlyCore
    }

    suspend fun redeem(unspentOutput: UnspentOutput, address: String, memo: String?, feeRate: FeeRate, sortType: TransactionDataSortType, rbfEnabled: Boolean): FullTransaction {
        return transactionCreator?.create(unspentOutput, address, memo, feeRate, sortType, rbfEnabled) ?: throw CoreError.ReadOnlyCore
    }

    suspend fun signRawTransaction(
        rawTransaction: ByteArray,
        unspentOutputs: List<UnspentOutput>,
    ): FullTransaction {
        return transactionCreator?.signRawTransaction(rawTransaction, unspentOutputs) ?: throw CoreError.ReadOnlyCore
    }

    suspend fun signMessage(address: String, message: String, format: MessageSignatureFormat): String {
        return messageSigner.sign(address, message, format)
    }

    fun serializeTransaction(transaction: FullTransaction, withWitness: Boolean = true): ByteArray {
        return transactionCreator?.serialize(transaction, withWitness) ?: throw CoreError.ReadOnlyCore
    }

    fun processCreatedTransaction(transaction: FullTransaction): FullTransaction {
        return transactionCreator?.processCreated(transaction) ?: throw CoreError.ReadOnlyCore
    }

    fun processCreatedTransactionLocally(transaction: FullTransaction): FullTransaction {
        return transactionCreator?.processCreatedLocally(transaction) ?: throw CoreError.ReadOnlyCore
    }

    fun processRelayedTransactionLocally(transaction: FullTransaction): FullTransaction {
        return transactionCreator?.processRelayedLocally(transaction) ?: throw CoreError.ReadOnlyCore
    }

    suspend fun broadcastRawTransaction(rawTransactionHex: String): RawTransactionBroadcastResult {
        return transactionCreator?.broadcastRawTransaction(rawTransactionHex) ?: throw CoreError.ReadOnlyCore
    }

    fun transactionBroadcastInfo(transactionHash: String): TransactionBroadcastInfo {
        val transaction = storedTransaction(transactionHash)
        val stage = transaction.broadcastStage()
        val ownPending = transaction?.takeIf { stage == TransactionBroadcastInfo.Stage.Pending && it.isOwnOutgoing }

        return TransactionBroadcastInfo(
            stage = stage,
            hasBroadcastRecord = ownPending?.let { transactionSender?.hasBroadcastRecord(it.hash) },
            connectedPeers = peerManager.connected().size,
            readyPeers = peerManager.readyPears().size,
            minPeers = transactionSender?.minConnectedPeerSize,
        )
    }

    suspend fun rebroadcastTransaction(transactionHash: String): RebroadcastResult {
        val sender = transactionSender ?: return RebroadcastResult.NotPending
        val transaction = storedTransaction(transactionHash)

        return when (transaction.broadcastStage()) {
            TransactionBroadcastInfo.Stage.InNetwork,
            TransactionBroadcastInfo.Stage.Confirmed -> RebroadcastResult.InNetwork

            // A replaced (speed-up/cancel) original must not compete with its replacement again.
            TransactionBroadcastInfo.Stage.Pending -> transaction?.takeIf { it.isOwnOutgoing && it.conflictingTxHash == null }
                ?.let { sender.rebroadcastTransaction(it.hash) }
                ?: RebroadcastResult.NotPending

            TransactionBroadcastInfo.Stage.NotFound,
            TransactionBroadcastInfo.Stage.Invalid -> RebroadcastResult.NotPending
        }
    }

    // Accepts only the 64-hex reversed hash the kit exposes; anything else is not found.
    private fun storedTransaction(transactionHash: String): Transaction? {
        if (!Regex("[0-9a-fA-F]{64}").matches(transactionHash)) return null

        val hash = transactionHash.hexToByteArray().reversedArray()
        return storage.getTransaction(hash) ?: storage.getInvalidTransaction(hash)
    }

    private fun Transaction?.broadcastStage(): TransactionBroadcastInfo.Stage = when {
        this == null -> TransactionBroadcastInfo.Stage.NotFound
        status == Transaction.Status.INVALID -> TransactionBroadcastInfo.Stage.Invalid
        blockHash != null -> TransactionBroadcastInfo.Stage.Confirmed
        status == Transaction.Status.NEW -> TransactionBroadcastInfo.Stage.Pending
        else -> TransactionBroadcastInfo.Stage.InNetwork
    }

    private val Transaction.isOwnOutgoing: Boolean
        get() = isMine && isOutgoing

    fun transactionOutput(value: Long, address: String): TransactionOutput =
        TransactionOutput(value = value, index = 0, address = addressConverter.convert(address))

    fun receiveAddress(): String {
        return addressConverter.convert(publicKeyManager.receivePublicKey(), purpose.scriptType).stringValue
    }

    fun address(publicKey: PublicKey): Address {
        return addressConverter.convert(publicKey, purpose.scriptType)
    }

    fun usedAddresses(change: Boolean): List<UsedAddress> {
        return publicKeyManager.usedExternalPublicKeys(change).map {
            UsedAddress(
                index = it.index,
                address = addressConverter.convert(it, purpose.scriptType).stringValue
            )
        }.sortedBy { it.index }
    }

    fun receivePublicKey(): PublicKey {
        return publicKeyManager.receivePublicKey()
    }

    fun changePublicKey(): PublicKey {
        return publicKeyManager.changePublicKey()
    }

    fun getPublicKeyByPath(path: String): PublicKey {
        return publicKeyManager.getPublicKeyByPath(path)
    }

    fun validateAddress(address: String, pluginData: Map<Byte, IPluginData> = mapOf()) {
        pluginManager.validateAddress(addressConverter.convert(address).requireSendable(), pluginData)
    }

    fun parsePaymentAddress(paymentAddress: String): BitcoinPaymentData {
        return paymentAddressParser.parse(paymentAddress)
    }

    fun showDebugInfo() {
        publicKeyManager.fillGap()
        storage.getPublicKeys().forEach { pubKey ->
            try {
//                    val scriptType = if (network is MainNetBitcoinCash || network is TestNetBitcoinCash)
//                        ScriptType.P2PKH else
//                        ScriptType.P2WPKH

                val legacy = addressConverter.convert(pubKey.publicKeyHash, ScriptType.P2PKH).stringValue
//                    val wpkh = addressConverter.convert(pubKey.scriptHashP2WPKH, ScriptType.P2SH).string
//                    val bechAddress = try {
//                        addressConverter.convert(OpCodes.push(0) + OpCodes.push(pubKey.publicKeyHash), scriptType).string
//                    } catch (e: Exception) {
//                        ""
//                    }
                println("${pubKey.index} --- extrnl: ${pubKey.external} --- hash: ${pubKey.publicKeyHash.toHexString()} ---- legacy: $legacy")
//                    println("legacy: $legacy --- bech32: $bechAddress --- SH(WPKH): $wpkh")
            } catch (e: Exception) {
                println(e.message)
            }
        }
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        statusInfo["Synced Until"] = lastBlockInfo?.timestamp?.let { Date(it * 1000) } ?: "N/A"
        statusInfo["Syncing Peer"] = initialDownload.syncPeer?.host ?: "N/A"
        statusInfo["Unreached Hosts"] = storage.getUnreachedHostCount()
        statusInfo["Total discovered Peers"] = storage.getDiscoveredPeersCount().toString()
        statusInfo["Connected Peers"] = peerManager.connected().size.toString()
        statusInfo["Derivation"] = purpose.description
        statusInfo["Sync State"] = syncState.toString()
        statusInfo["Last Block Height"] = lastBlockInfo?.height ?: "N/A"

        val peers = LinkedHashMap<String, Any>()
        peerManager.connected().forEachIndexed { index, peer ->

            val peerStatus = LinkedHashMap<String, Any>()
            peerStatus["Status"] = if (peer.synced) "Synced" else "Not Synced"
            peerStatus["Host"] = peer.host
            peerStatus["Best Block"] = peer.announcedLastBlockHeight
            peerStatus["User Agent"] = peer.subVersion

            peer.tasks.let { peerTasks ->
                if (peerTasks.isEmpty()) {
                    peerStatus["tasks"] = "no tasks"
                } else {
                    val tasks = LinkedHashMap<String, Any>()
                    peerTasks.forEach { task ->
                        tasks[task.javaClass.simpleName] = "[${task.state}]"
                    }
                    peerStatus["tasks"] = tasks
                }
            }

            peers["Peer ${index + 1}"] = peerStatus
        }

        statusInfo.putAll(peers)

        return statusInfo
    }

    //
    // DataProvider Listener implementations
    //
    override fun onTransactionsUpdate(inserted: List<TransactionInfo>, updated: List<TransactionInfo>) {
        listenerExecutor.execute {
            listener?.onTransactionsUpdate(inserted, updated)
        }
    }

    override fun onTransactionsDelete(hashes: List<String>) {
        listenerExecutor.execute {
            listener?.onTransactionsDelete(hashes)
        }
    }

    override fun onBalanceUpdate(balance: BalanceInfo) {
        listenerExecutor.execute {
            listener?.onBalanceUpdate(balance)
        }
    }

    override fun onLastBlockInfoUpdate(blockInfo: BlockInfo) {
        listenerExecutor.execute {
            listener?.onLastBlockInfoUpdate(blockInfo)
        }
    }

    //
    // IKitStateManagerListener implementations
    //
    override fun onKitStateUpdate(state: KitState) {
        listenerExecutor.execute {
            listener?.onKitStateUpdate(state)
        }
    }

    fun watchTransaction(filter: TransactionFilter, listener: WatchedTransactionManager.Listener) {
        watchedTransactionManager.add(filter, listener)
    }

    fun refreshBalance() {
        dataProvider.triggerBalanceUpdate()
    }

    fun maximumSpendableValue(
        address: String?,
        memo: String?,
        feeRate: FeeRate,
        unspentOutputInfos: List<UnspentOutputInfo>?,
        pluginData: Map<Byte, IPluginData>,
        changeToFirstInput: Boolean,
        filters: UtxoFilters
    ): Long {
        if (transactionFeeCalculator == null) throw CoreError.ReadOnlyCore

        val outputs = unspentOutputInfos?.let { getOutputsFromInfos(it, filters) }

        val spendableBalance = when {
            outputs == null && filters.isEmpty() -> {
                balance.spendable
            }
            outputs != null -> {
                outputs.sumOf { it.output.value }
            }
            else -> {
                unspentOutputSelector.getAllSpendable(filters).sumOf { it.output.value }
            }
        }

        val sendAllFee = transactionFeeCalculator.sendInfo(
            value = spendableBalance,
            feeRate = feeRate,
            senderPay = false,
            toAddress = address,
            memo = memo,
            unspentOutputs = outputs,
            pluginData = pluginData,
            changeToFirstInput = changeToFirstInput,
            filters = filters,
        ).fee

        return max(0L, spendableBalance - sendAllFee)
    }

    private fun getOutputsFromInfos(
        unspentOutputInfos: List<UnspentOutputInfo>,
        filters: UtxoFilters,
    ): List<UnspentOutput> {
        val allSpendable = unspentOutputSelector.getAllSpendable(filters)

        return unspentOutputInfos.mapNotNull { unspentOutputInfo ->
            allSpendable.firstOrNull { unspentOutput ->
                unspentOutput.transaction.hash.contentEquals(unspentOutputInfo.transactionHash) &&
                        unspentOutput.output.index == unspentOutputInfo.outputIndex
            }
        }
    }

    fun minimumSpendableValue(address: String?): Int {
        // by default script type is P2PKH, since it is most used
        val scriptType = when {
            address != null -> addressConverter.convert(address).scriptType
            else -> ScriptType.P2PKH
        }

        return dustCalculator?.dust(scriptType) ?: throw CoreError.ReadOnlyCore
    }

    fun getRawTransaction(transactionHash: String): String? {
        return dataProvider.getRawTransaction(transactionHash)
    }

    fun getTransaction(hash: String): TransactionInfo? {
        return dataProvider.getTransaction(hash)
    }

    fun replacementTransaction(
        transactionHash: String,
        type: ReplacementType
    ): ReplacementTransaction {
        val replacementTransactionBuilder = this.replacementTransactionBuilder ?: throw CoreError.ReadOnlyCore

        val (mutableTransaction, fullInfo, descendantTransactionHashes) =
            replacementTransactionBuilder.replacementTransaction(transactionHash, type)
        val info = dataProvider.transactionInfo(fullInfo)
        return ReplacementTransaction(mutableTransaction, info, descendantTransactionHashes)
    }

    suspend fun send(replacementTransaction: ReplacementTransaction): FullTransaction {
        val transactionCreator = this.transactionCreator ?: throw CoreError.ReadOnlyCore

        return transactionCreator.create(replacementTransaction.mutableTransaction)
    }

    fun minSpeedUpFeeRate(transactionHash: String): FeeRate {
        val replacementTransactionBuilder = this.replacementTransactionBuilder ?: throw CoreError.ReadOnlyCore

        return replacementTransactionBuilder.minSpeedUpFeeRate(transactionHash)
    }

    fun cancelTransactionInfo(transactionHash: String, address: Address): ReplacementTransactionInfo? {
        return replacementTransactionBuilder?.cancelInfo(transactionHash, address)
    }

    sealed class SyncSubstatus {
        data class WaitingForPeers(val connected: Int, val required: Int) : SyncSubstatus()
    }

    sealed class KitState {
        object Synced : KitState()
        class NotSynced(val exception: Throwable) : KitState()
        class Syncing(val progress: Double, val substatus: SyncSubstatus? = null, val maxBlockHeight: Int? = null) : KitState()
        class ApiSyncing(val transactions: Int) : KitState()

        override fun equals(other: Any?) = when {
            this is Synced && other is Synced -> true
            this is NotSynced && other is NotSynced -> exception == other.exception
            this is Syncing && other is Syncing -> this.progress == other.progress && this.substatus == other.substatus && this.maxBlockHeight == other.maxBlockHeight
            this is ApiSyncing && other is ApiSyncing -> this.transactions == other.transactions
            else -> false
        }

        override fun toString() = when (this) {
            is Synced -> "Synced"
            is NotSynced -> "NotSynced-${this.exception.javaClass.simpleName}"
            is Syncing -> {
                val sub = this.substatus?.let { " ($it)" }.orEmpty()
                "Syncing-${(this.progress * 100).roundToInt() / 100.0}$sub"
            }
            is ApiSyncing -> "ApiSyncing-$transactions"
        }

        override fun hashCode(): Int {
            var result = javaClass.hashCode()
            if (this is Syncing) {
                result = 31 * result + progress.hashCode()
                result = 31 * result + (substatus?.hashCode() ?: 0)
                result = 31 * result + (maxBlockHeight?.hashCode() ?: 0)
            }
            if (this is NotSynced) {
                result = 31 * result + exception.hashCode()
            }
            if (this is ApiSyncing) {
                result = 31 * result + transactions.hashCode()
            }
            return result
        }
    }

    sealed class SyncMode {
        class Full : SyncMode()
        class Api : SyncMode()
        class Blockchair : SyncMode()
    }

    sealed class StateError : Exception() {
        class NotStarted : StateError()
        class NoInternet : StateError()
    }

    sealed class CoreError : Exception() {
        object ReadOnlyCore : CoreError()
    }

    sealed class SendType {
        object P2P: SendType()
        class API(val blockchairApi: BlockchairApi): SendType()
    }

    companion object {
        fun firstAddress(seed: ByteArray, purpose: Purpose, network: Network, addressConverter: AddressConverterChain) : Address {
            val wallet = Wallet(HDWallet(seed, network.coinType, purpose), 20)
            val publicKey = wallet.publicKey(0, 0, true)

            return addressConverter.convert(publicKey, purpose.scriptType)
        }

        fun firstAddress(
            extendedKey: HDExtendedKey,
            purpose: Purpose,
            network: Network,
            addressConverter: AddressConverterChain
        ): Address {
            val publicKey = if (!extendedKey.isPublic) {
                when (extendedKey.derivedType) {
                    HDExtendedKey.DerivedType.Master -> {
                        val wallet = Wallet(HDWallet(extendedKey.key, network.coinType, purpose), 0)
                        wallet.publicKey(0, 0, true)
                    }

                    HDExtendedKey.DerivedType.Account -> {
                        val wallet = AccountWallet(HDWalletAccount(extendedKey.key), 0)
                        wallet.publicKey(0,true)
                    }

                    HDExtendedKey.DerivedType.Bip32 -> {
                        throw IllegalStateException("Custom Bip32 Extended Keys are not supported")
                    }
                }
            } else {
                when (extendedKey.derivedType) {
                    HDExtendedKey.DerivedType.Account -> {
                        val wallet = WatchAccountWallet(HDWalletAccountWatch(extendedKey.key), 0)
                        wallet.publicKey(0,true)
                    }

                    HDExtendedKey.DerivedType.Bip32, HDExtendedKey.DerivedType.Master -> {
                        throw IllegalStateException("Only Account Extended Public Keys are supported")
                    }
                }
            }

            return addressConverter.convert(publicKey, purpose.scriptType)
        }
    }

}
