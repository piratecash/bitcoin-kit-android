package io.horizontalsystems.dashkit

import co.touchlab.kermit.Logger
import io.horizontalsystems.bitcoincore.AbstractKit
import io.horizontalsystems.bitcoincore.BitcoinCore
import io.horizontalsystems.bitcoincore.BitcoinCore.SyncMode
import io.horizontalsystems.bitcoincore.BitcoinCoreBuilder
import io.horizontalsystems.bitcoincore.DustCalculator
import io.horizontalsystems.bitcoincore.apisync.BiApiTransactionProvider
import io.horizontalsystems.bitcoincore.apisync.InsightApi
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairApi
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairBlockHashFetcher
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairTransactionProvider
import io.horizontalsystems.bitcoincore.blocks.validators.BlockValidatorChain
import io.horizontalsystems.bitcoincore.blocks.validators.BlockValidatorSet
import io.horizontalsystems.bitcoincore.blocks.validators.ProofOfWorkValidator
import io.horizontalsystems.bitcoincore.core.IConnectionManager
import io.horizontalsystems.bitcoincore.core.IPeerAddressSource
import io.horizontalsystems.bitcoincore.extensions.hexToByteArray
import io.horizontalsystems.bitcoincore.extensions.toReversedHex
import io.horizontalsystems.bitcoincore.managers.ApiSyncStateManager
import io.horizontalsystems.bitcoincore.managers.Bip44RestoreKeyConverter
import io.horizontalsystems.bitcoincore.managers.BlockValidatorHelper
import io.horizontalsystems.bitcoincore.managers.UnspentOutputSelector
import io.horizontalsystems.bitcoincore.managers.UnspentOutputSelectorSingleNoChange
import io.horizontalsystems.bitcoincore.models.Address
import io.horizontalsystems.bitcoincore.models.BalanceInfo
import io.horizontalsystems.bitcoincore.models.BlockInfo
import io.horizontalsystems.bitcoincore.models.Checkpoint
import io.horizontalsystems.bitcoincore.models.TransactionFilterType
import io.horizontalsystems.bitcoincore.models.TransactionInfo
import io.horizontalsystems.bitcoincore.models.WatchAddressPublicKey
import io.horizontalsystems.bitcoincore.network.Network
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.CoreDatabase
import io.horizontalsystems.bitcoincore.storage.DatabaseEncryption
import io.horizontalsystems.bitcoincore.storage.DatabaseMigrationResult
import io.horizontalsystems.bitcoincore.storage.Storage
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.builder.IInputSigner
import io.horizontalsystems.bitcoincore.transactions.builder.ISchnorrInputSigner
import io.horizontalsystems.bitcoincore.utils.Base58AddressConverter
import io.horizontalsystems.bitcoincore.utils.MerkleBranch
import io.horizontalsystems.bitcoincore.utils.PaymentAddressParser
import io.horizontalsystems.dashkit.core.DashTransactionInfoConverter
import io.horizontalsystems.dashkit.core.SingleSha256Hasher
import io.horizontalsystems.dashkit.instantsend.ISLockPeerValidator
import io.horizontalsystems.dashkit.instantsend.InstantSendFactory
import io.horizontalsystems.dashkit.instantsend.InstantSendLockValidator
import io.horizontalsystems.dashkit.instantsend.InstantTransactionManager
import io.horizontalsystems.dashkit.instantsend.TransactionLockVoteValidator
import io.horizontalsystems.dashkit.instantsend.instantsendlock.InstantSendLockHandler
import io.horizontalsystems.dashkit.instantsend.instantsendlock.InstantSendLockManager
import io.horizontalsystems.dashkit.instantsend.transactionlockvote.TransactionLockVoteHandler
import io.horizontalsystems.dashkit.instantsend.transactionlockvote.TransactionLockVoteManager
import io.horizontalsystems.dashkit.managers.ConfirmedUnspentOutputProvider
import io.horizontalsystems.dashkit.managers.MasternodeListManager
import io.horizontalsystems.dashkit.managers.MasternodeListSyncer
import io.horizontalsystems.dashkit.managers.MasternodeSortedList
import io.horizontalsystems.dashkit.managers.QuorumListManager
import io.horizontalsystems.dashkit.managers.QuorumSortedList
import io.horizontalsystems.dashkit.masternodelist.MasternodeCbTxHasher
import io.horizontalsystems.dashkit.masternodelist.MasternodeListMerkleRootCalculator
import io.horizontalsystems.dashkit.masternodelist.MerkleRootCreator
import io.horizontalsystems.dashkit.masternodelist.MerkleRootHasher
import io.horizontalsystems.dashkit.masternodelist.QuorumListMerkleRootCalculator
import io.horizontalsystems.dashkit.messages.GetMasternodeListDiffMessageSerializer
import io.horizontalsystems.dashkit.messages.ISDLockMessageParser
import io.horizontalsystems.dashkit.messages.ISLockMessageParser
import io.horizontalsystems.dashkit.messages.MasternodeListDiffMessageParser
import io.horizontalsystems.dashkit.messages.TransactionLockMessageParser
import io.horizontalsystems.dashkit.messages.TransactionLockVoteMessageParser
import io.horizontalsystems.dashkit.messages.TransactionMessageParser
import io.horizontalsystems.dashkit.models.CoinbaseTransactionSerializer
import io.horizontalsystems.dashkit.models.DashTransactionInfo
import io.horizontalsystems.dashkit.models.InstantTransactionState
import io.horizontalsystems.dashkit.storage.DashKitDatabase
import io.horizontalsystems.dashkit.storage.DashStorage
import io.horizontalsystems.dashkit.tasks.PeerTaskFactory
import io.horizontalsystems.dashkit.validators.DarkGravityWaveTestnetValidator
import io.horizontalsystems.dashkit.validators.DarkGravityWaveValidator
import io.horizontalsystems.dashlib.BLS
import io.horizontalsystems.databasenaming.DatabaseNameResolver
import io.horizontalsystems.hdwalletkit.HDExtendedKey
import io.horizontalsystems.hdwalletkit.HDWallet.Purpose
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.reactivex.Single
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

private val log = Logger.withTag("DASH")

class DashKit : AbstractKit, IInstantTransactionDelegate, BitcoinCore.Listener {
    enum class NetworkType {
        MainNet,
        TestNet
    }

    interface Listener {
        fun onTransactionsUpdate(inserted: List<TransactionInfo>, updated: List<TransactionInfo>)
        fun onTransactionsDelete(hashes: List<String>)
        fun onBalanceUpdate(balance: BalanceInfo)
        fun onLastBlockInfoUpdate(blockInfo: BlockInfo)
        fun onKitStateUpdate(state: BitcoinCore.KitState)
    }

    var listener: Listener? = null

    override var bitcoinCore: BitcoinCore
    override var network: Network

    private val dashStorage: DashStorage
    private val instantSend: InstantSend
    private val dashTransactionInfoConverter: DashTransactionInfoConverter
    private val masternodeListManager: MasternodeListManager

    private val coreStorage: Storage

    private val mutex = Mutex()
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    constructor(
        dataDir: String,
        connectionManager: IConnectionManager,
        words: List<String>,
        passphrase: String,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false
    ) : this(
        dataDir,
        connectionManager,
        Mnemonic().toSeed(words, passphrase),
        walletId,
        networkType,
        peerSize,
        minConnectedPeerSize,
        syncMode,
        confirmationsThreshold,
        initWithEmptySeeds
    )

    constructor(
        dataDir: String,
        databaseKey: ByteArray,
        connectionManager: IConnectionManager,
        words: List<String>,
        passphrase: String,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false,
        nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
    ) : this(
        dataDir, databaseKey, connectionManager, Mnemonic().toSeed(words, passphrase), walletId,
        networkType, peerSize, minConnectedPeerSize, syncMode, confirmationsThreshold, initWithEmptySeeds,
        nameResolver = nameResolver,
    )

    constructor(
        dataDir: String,
        connectionManager: IConnectionManager,
        seed: ByteArray,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false
    ) : this(
        dataDir = dataDir,
        connectionManager = connectionManager,
        extendedKey = HDExtendedKey(seed, Purpose.BIP44),
        walletId = walletId,
        networkType = networkType,
        peerSize = peerSize,
        minConnectedPeerSize = minConnectedPeerSize,
        syncMode = syncMode,
        confirmationsThreshold = confirmationsThreshold,
        initWithEmptySeeds = initWithEmptySeeds
    )

    constructor(
        dataDir: String,
        databaseKey: ByteArray,
        connectionManager: IConnectionManager,
        seed: ByteArray,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false,
        nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
    ) : this(
        dataDir = dataDir,
        connectionManager = connectionManager,
        extendedKey = HDExtendedKey(seed, Purpose.BIP44),
        watchAddress = null,
        walletId = walletId,
        networkType = networkType,
        peerSize = peerSize,
        minConnectedPeerSize = minConnectedPeerSize,
        syncMode = syncMode,
        confirmationsThreshold = confirmationsThreshold,
        initWithEmptySeeds = initWithEmptySeeds,
        iInputSigner = null,
        iSchnorrInputSigner = null,
        databaseKey = databaseKey,
        nameResolver = nameResolver,
    )

    constructor(
        dataDir: String,
        connectionManager: IConnectionManager,
        watchAddress: String,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false,
        iInputSigner: IInputSigner? = null,
        iSchnorrInputSigner: ISchnorrInputSigner? = null
    ) : this(
        dataDir = dataDir,
        connectionManager = connectionManager,
        extendedKey = null,
        watchAddress = parseAddress(watchAddress, network(networkType, initWithEmptySeeds)),
        walletId = walletId,
        networkType = networkType,
        peerSize = peerSize,
        minConnectedPeerSize = minConnectedPeerSize,
        syncMode = syncMode,
        confirmationsThreshold = confirmationsThreshold,
        initWithEmptySeeds = initWithEmptySeeds,
        iInputSigner = iInputSigner,
        iSchnorrInputSigner = iSchnorrInputSigner
    )

    constructor(
        dataDir: String,
        databaseKey: ByteArray,
        connectionManager: IConnectionManager,
        watchAddress: String,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false,
        iInputSigner: IInputSigner? = null,
        iSchnorrInputSigner: ISchnorrInputSigner? = null,
        nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
    ) : this(
        dataDir = dataDir,
        connectionManager = connectionManager,
        extendedKey = null,
        watchAddress = parseAddress(watchAddress, network(networkType, initWithEmptySeeds)),
        walletId = walletId,
        networkType = networkType,
        peerSize = peerSize,
        minConnectedPeerSize = minConnectedPeerSize,
        syncMode = syncMode,
        confirmationsThreshold = confirmationsThreshold,
        initWithEmptySeeds = initWithEmptySeeds,
        iInputSigner = iInputSigner,
        iSchnorrInputSigner = iSchnorrInputSigner,
        databaseKey = databaseKey,
        nameResolver = nameResolver,
    )

    constructor(
        dataDir: String,
        connectionManager: IConnectionManager,
        extendedKey: HDExtendedKey,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false,
        iInputSigner: IInputSigner? = null,
        iSchnorrInputSigner: ISchnorrInputSigner? = null
    ) : this(
        dataDir = dataDir,
        connectionManager = connectionManager,
        extendedKey = extendedKey,
        watchAddress = null,
        walletId = walletId,
        networkType = networkType,
        peerSize = peerSize,
        minConnectedPeerSize = minConnectedPeerSize,
        syncMode = syncMode,
        confirmationsThreshold = confirmationsThreshold,
        initWithEmptySeeds = initWithEmptySeeds,
        iInputSigner = iInputSigner,
        iSchnorrInputSigner = iSchnorrInputSigner
    )

    constructor(
        dataDir: String,
        databaseKey: ByteArray,
        connectionManager: IConnectionManager,
        extendedKey: HDExtendedKey,
        walletId: String,
        networkType: NetworkType = defaultNetworkType,
        peerSize: Int = defaultPeerSize,
        minConnectedPeerSize: Int = defaultMinConnectedPeerSize,
        syncMode: SyncMode = defaultSyncMode,
        confirmationsThreshold: Int = defaultConfirmationsThreshold,
        initWithEmptySeeds: Boolean = false,
        iInputSigner: IInputSigner? = null,
        iSchnorrInputSigner: ISchnorrInputSigner? = null,
        nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
    ) : this(
        dataDir = dataDir,
        connectionManager = connectionManager,
        extendedKey = extendedKey,
        watchAddress = null,
        walletId = walletId,
        networkType = networkType,
        peerSize = peerSize,
        minConnectedPeerSize = minConnectedPeerSize,
        syncMode = syncMode,
        confirmationsThreshold = confirmationsThreshold,
        initWithEmptySeeds = initWithEmptySeeds,
        iInputSigner = iInputSigner,
        iSchnorrInputSigner = iSchnorrInputSigner,
        databaseKey = databaseKey,
        nameResolver = nameResolver,
    )

    /**
     * @constructor Creates and initializes the BitcoinKit
     * @param dataDir Absolute path of the app's `databases` directory
     *   (`context.getDatabasePath("x").parent`); any other directory opens an empty database.
     * @param connectionManager Source of network connectivity state.
     * @param extendedKey HDExtendedKey that contains HDKey and version
     * @param watchAddress address for watching in read-only mode
     * @param walletId an arbitrary ID of type String.
     * @param networkType The network type. The default is MainNet.
     * @param peerSize The # of peer-nodes required. The default is 10 peers.
     * @param minConnectedPeerSize The minimum # of connected peers required to broadcast. Default is 2 peers.
     * @param syncMode How the kit syncs with the blockchain. The default is SyncMode.Api().
     * @param confirmationsThreshold How many confirmations required to be considered confirmed. The default is 6 confirmations.
     */
    private constructor(
        dataDir: String,
        connectionManager: IConnectionManager,
        extendedKey: HDExtendedKey?,
        watchAddress: Address?,
        walletId: String,
        networkType: NetworkType,
        peerSize: Int,
        minConnectedPeerSize: Int,
        syncMode: SyncMode,
        confirmationsThreshold: Int,
        initWithEmptySeeds: Boolean,
        iInputSigner: IInputSigner?,
        iSchnorrInputSigner: ISchnorrInputSigner?,
        databaseKey: ByteArray? = null,
        nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
    ) {
        val coreDatabase =
            CoreDatabase.getInstance(dataDir, getDatabaseNameCore(networkType, walletId, syncMode), databaseKey, nameResolver)
        val dashDatabase =
            DashKitDatabase.getInstance(dataDir, getDatabaseName(networkType, walletId, syncMode), databaseKey, nameResolver)

        coreStorage = Storage(coreDatabase)
        dashStorage = DashStorage(dashDatabase, coreStorage)

        network = network(networkType, initWithEmptySeeds)

        val checkpoint = Checkpoint.resolveCheckpoint(syncMode, network, coreStorage)
        val apiSyncStateManager =
            ApiSyncStateManager(coreStorage, network.syncableFromApi && syncMode !is SyncMode.Full)

        val apiTransactionProvider =
            apiTransactionProvider(networkType, syncMode, apiSyncStateManager)

        val paymentAddressParser = PaymentAddressParser("dash", removeScheme = true)
        val instantTransactionManager =
            InstantTransactionManager(dashStorage, InstantSendFactory(), InstantTransactionState())

        dashTransactionInfoConverter = DashTransactionInfoConverter(instantTransactionManager)

        val blockHelper = BlockValidatorHelper(coreStorage)

        val blockValidatorSet = BlockValidatorSet()
        blockValidatorSet.addBlockValidator(ProofOfWorkValidator())

        val blockValidatorChain = BlockValidatorChain()

        if (network is MainNetDash) {
            blockValidatorChain.add(
                DarkGravityWaveValidator(
                    blockHelper = blockHelper,
                    heightInterval = heightInterval,
                    targetTimespan = targetTimespan,
                    maxTargetBits = maxTargetBits,
                    powDGWHeight = 68589
                )
            )
        } else {
            blockValidatorChain.add(
                DarkGravityWaveTestnetValidator(
                    targetSpacing,
                    targetTimespan,
                    maxTargetBits,
                    4002
                )
            )
            blockValidatorChain.add(
                DarkGravityWaveValidator(
                    blockHelper,
                    heightInterval,
                    targetTimespan,
                    maxTargetBits,
                    4002
                )
            )
        }

        blockValidatorSet.addBlockValidator(blockValidatorChain)

        val watchAddressPublicKey = watchAddress?.let {
            WatchAddressPublicKey(watchAddress.lockingScriptPayload, watchAddress.scriptType)
        }

        bitcoinCore = BitcoinCoreBuilder()
            .setConnectionManager(connectionManager)
            .setExtendedKey(extendedKey)
            .setWatchAddressPublicKey(watchAddressPublicKey)
            .setPurpose(Purpose.BIP44)
            .setNetwork(network)
            .setCheckpoint(checkpoint)
            .setPaymentAddressParser(paymentAddressParser)
            .setMinConnectedPeerSize(minConnectedPeerSize)
            .setPeerSize(peerSize)
            .setSyncMode(syncMode)
            .setConfirmationThreshold(confirmationsThreshold)
            .setStorage(coreStorage)
            .setBlockHeaderHasher(X11Hasher())
            .setApiTransactionProvider(apiTransactionProvider)
            .setApiSyncStateManager(apiSyncStateManager)
            .setNetworkErrorHolder(networkErrorHolder)
            .setTransactionInfoConverter(dashTransactionInfoConverter)
            .setBlockValidator(blockValidatorSet)
            .setAllowBroadcastFromUnsyncedPeers(true)
            .apply {
                if (iInputSigner != null && iSchnorrInputSigner != null) {
                    setSigners(iInputSigner, iSchnorrInputSigner)
                }
            }
            .setInstantChecker(instantTransactionManager)
            .build()

        bitcoinCore.listener = this

        //  extending bitcoinCore
        val transactionSerializer = BaseTransactionSerializer()

        bitcoinCore.addMessageParser(MasternodeListDiffMessageParser(transactionSerializer))
            .addMessageParser(TransactionLockMessageParser(transactionSerializer))
            .addMessageParser(TransactionLockVoteMessageParser())
            .addMessageParser(ISLockMessageParser())
            .addMessageParser(ISDLockMessageParser())
            .addMessageParser(TransactionMessageParser(transactionSerializer))

        bitcoinCore.addMessageSerializer(GetMasternodeListDiffMessageSerializer())

        val merkleRootHasher = MerkleRootHasher()
        val merkleRootCreator = MerkleRootCreator(merkleRootHasher)
        val masternodeListMerkleRootCalculator =
            MasternodeListMerkleRootCalculator(merkleRootCreator)
        val masternodeCbTxHasher =
            MasternodeCbTxHasher(
                CoinbaseTransactionSerializer(transactionSerializer),
                merkleRootHasher
            )

        val quorumListManager = QuorumListManager(
            dashStorage,
            QuorumListMerkleRootCalculator(merkleRootCreator),
            QuorumSortedList()
        )
        masternodeListManager = MasternodeListManager(
            dashStorage,
            masternodeListMerkleRootCalculator,
            masternodeCbTxHasher,
            MerkleBranch(),
            MasternodeSortedList(),
            quorumListManager,
            network.logTag
        )
        val masternodeSyncer = MasternodeListSyncer(
            bitcoinCore,
            PeerTaskFactory(),
            masternodeListManager,
            bitcoinCore.initialDownload,
            coreStorage,
            network.logTag
        )

        bitcoinCore.addPeerTaskHandler(masternodeSyncer)
        bitcoinCore.addPeerSyncListener(masternodeSyncer)
        bitcoinCore.addPeerGroupListener(masternodeSyncer)

        val base58AddressConverter =
            Base58AddressConverter(network.addressVersion, network.addressScriptVersion)
        bitcoinCore.addRestoreKeyConverter(Bip44RestoreKeyConverter(base58AddressConverter))

        val singleHasher = SingleSha256Hasher()
        val bls = BLS()
        val transactionLockVoteValidator =
            TransactionLockVoteValidator(dashStorage, singleHasher, bls)
        val instantSendLockValidator = InstantSendLockValidator(network.logTag)

        val transactionLockVoteManager = TransactionLockVoteManager(transactionLockVoteValidator)
        val instantSendLockManager = InstantSendLockManager(instantSendLockValidator)

        val islockPeerValidator = ISLockPeerValidator(network.logTag)

        val instantSendLockHandler =
            InstantSendLockHandler(
                instantTransactionManager,
                instantSendLockManager,
                islockPeerValidator,
                bitcoinCore.peerGroup.getPeerManager(),
                network.logTag
            )
        instantSendLockHandler.delegate = this
        val transactionLockVoteHandler =
            TransactionLockVoteHandler(instantTransactionManager, transactionLockVoteManager)
        transactionLockVoteHandler.delegate = this

        val instantSend = InstantSend(
            bitcoinCore.transactionSyncer,
            transactionLockVoteHandler,
            instantSendLockHandler
        )
        this.instantSend = instantSend

        bitcoinCore.addInventoryItemsHandler(instantSend)
        bitcoinCore.addPeerTaskHandler(instantSend)

        val calculator = TransactionSizeCalculator()
        val dustCalculator = DustCalculator(network.dustRelayTxFee, calculator)
        val confirmedUnspentOutputProvider =
            ConfirmedUnspentOutputProvider(
                coreStorage,
                confirmationsThreshold,
                instantTransactionManager
            )
        bitcoinCore.prependUnspentOutputSelector(
            UnspentOutputSelector(
                calculator,
                dustCalculator,
                confirmedUnspentOutputProvider
            )
        )
        bitcoinCore.prependUnspentOutputSelector(
            UnspentOutputSelectorSingleNoChange(
                calculator,
                dustCalculator,
                confirmedUnspentOutputProvider
            )
        )
    }

    var peerAddressSource: IPeerAddressSource?
        get() = bitcoinCore.peerGroup.peerAddressSource
        set(value) {
            bitcoinCore.peerGroup.peerAddressSource = value
        }

    fun addPeers(dnsList: List<String>) {
        coroutineScope.launch {
            dnsList.map { host ->
                async {
                    getIpByUrl(host) ?: run {
                        coreStorage.addUnreachedHosts(host)
                        null
                    }
                }
            }.awaitAll().filterNotNull().flatten().run {
                mutex.withLock {
                    bitcoinCore.peerGroup.addPeers(this)
                }
            }
        }
    }

    private fun apiTransactionProvider(
        networkType: NetworkType,
        syncMode: SyncMode,
        apiSyncStateManager: ApiSyncStateManager
    ) = when (networkType) {
        NetworkType.MainNet -> {
            val insightApiProvider = InsightApi("https://insight.dash.org/insight-api", networkErrorHolder)

            if (syncMode is SyncMode.Blockchair) {
                val blockchairApi = BlockchairApi(network.blockchairChainId, networkErrorHolder)
                val blockchairBlockHashFetcher = BlockchairBlockHashFetcher(blockchairApi)
                val blockchairProvider =
                    BlockchairTransactionProvider(blockchairApi, blockchairBlockHashFetcher)

                BiApiTransactionProvider(
                    restoreProvider = insightApiProvider,
                    syncProvider = blockchairProvider,
                    syncStateManager = apiSyncStateManager
                )
            } else {
                insightApiProvider
            }
        }

        NetworkType.TestNet -> {
            InsightApi("https://testnet-insight.dash.org/insight-api", networkErrorHolder)
        }
    }

    fun dashTransactions(
        fromUid: String? = null,
        type: TransactionFilterType? = null,
        limit: Int? = null
    ): Single<List<DashTransactionInfo>> {
        return transactions(fromUid, type, limit).map {
            it.mapNotNull { it as? DashTransactionInfo }
        }
    }

    fun getDashTransaction(hash: String): DashTransactionInfo? {
        return getTransaction(hash) as? DashTransactionInfo
    }

    // BitcoinCore.Listener
    override fun onTransactionsUpdate(
        inserted: List<TransactionInfo>,
        updated: List<TransactionInfo>
    ) {
        // check for all new transactions if it's has instant lock
        inserted.map { it.transactionHash.hexToByteArray().reversedArray() }.forEach {
            log.d { "Transaction inserted: ${it.toReversedHex()}" }
            instantSend.handle(it)
        }

        listener?.onTransactionsUpdate(
            inserted.mapNotNull { it as? DashTransactionInfo },
            updated.mapNotNull { it as? DashTransactionInfo })
    }

    override fun onTransactionsDelete(hashes: List<String>) {
        listener?.onTransactionsDelete(hashes)
    }

    override fun onBalanceUpdate(balance: BalanceInfo) {
        listener?.onBalanceUpdate(balance)
    }

    override fun onLastBlockInfoUpdate(blockInfo: BlockInfo) {
        listener?.onLastBlockInfoUpdate(blockInfo)
    }

    override fun onKitStateUpdate(state: BitcoinCore.KitState) {
        listener?.onKitStateUpdate(state)
    }

    // IInstantTransactionDelegate
    override fun onUpdateInstant(transactionHash: ByteArray) {
        val transaction = dashStorage.getFullTransactionInfo(transactionHash) ?: return
        val transactionInfo = dashTransactionInfoConverter.transactionInfo(transaction)

        bitcoinCore.listenerExecutor.execute {
            listener?.onTransactionsUpdate(listOf(), listOf(transactionInfo))
        }
        bitcoinCore.refreshBalance()
    }

    fun masternodeCount(): Int =
        try {
            dashStorage.masternodes.size
        } catch (_: Exception) {
            0
        }

    fun quorumCount(): Int =
        try {
            dashStorage.quorums.size
        } catch (_: Exception) {
            0
        }

    companion object {
        const val maxTargetBits: Long = 0x1e0fffff

        const val targetSpacing = 150             // 2.5 min. for mining 1 Block
        const val targetTimespan = 3600L          // 1 hour for 24 blocks
        const val heightInterval = targetTimespan / targetSpacing

        val defaultNetworkType: NetworkType = NetworkType.MainNet
        val defaultSyncMode: SyncMode = SyncMode.Api()
        const val defaultPeerSize: Int = 10
        const val defaultMinConnectedPeerSize: Int = 2
        const val defaultConfirmationsThreshold: Int = 6

        internal fun getDatabaseNameCore(
            networkType: NetworkType,
            walletId: String,
            syncMode: SyncMode
        ) =
            "${getDatabaseName(networkType, walletId, syncMode)}-core"

        internal fun getDatabaseName(
            networkType: NetworkType,
            walletId: String,
            syncMode: SyncMode
        ) =
            "Dash-${networkType.name}-$walletId-${syncMode.javaClass.simpleName}"

        internal fun databaseNames(networkType: NetworkType, walletId: String): List<String> =
            DatabaseEncryption.supportedSyncModes().flatMap { syncMode ->
                listOf(
                    getDatabaseNameCore(networkType, walletId, syncMode),
                    getDatabaseName(networkType, walletId, syncMode),
                )
            }

        /** Must be called before constructing any kit for this wallet. */
        suspend fun migrateDatabases(
            dataDir: String,
            networkType: NetworkType,
            walletId: String,
            databaseKey: ByteArray,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ): DatabaseMigrationResult = DatabaseEncryption.migrateDatabases(
            dataDir = dataDir,
            databaseNames = databaseNames(networkType, walletId),
            migrationId = migrationId(networkType, walletId),
            databaseKey = databaseKey,
            nameResolver = nameResolver,
        )

        private fun parseAddress(address: String, network: Network): Address {
            return Base58AddressConverter(
                network.addressVersion,
                network.addressScriptVersion
            ).convert(address)
        }

        private fun network(networkType: NetworkType, initWithEmptySeeds: Boolean) =
            when (networkType) {
                NetworkType.MainNet -> MainNetDash(if (initWithEmptySeeds) emptyList() else MainNetDash.defaultSeeds)
                NetworkType.TestNet -> TestNetDash()
            }

        fun clear(
            dataDir: String,
            networkType: NetworkType,
            walletId: String,
            nameResolver: DatabaseNameResolver = DatabaseNameResolver.Identity,
        ) {
            DatabaseEncryption.clearDatabases(
                dataDir = dataDir,
                databaseNames = databaseNames(networkType, walletId),
                migrationId = migrationId(networkType, walletId),
                nameResolver = nameResolver,
            )
        }

        private fun migrationId(networkType: NetworkType, walletId: String): String =
            "dash-${networkType.name}-$walletId"

        private fun getIpByUrl(host: String): List<String>? = try {
            InetAddress
                .getAllByName(host)
                .filter { it !is Inet6Address }
                .mapNotNull { it.hostAddress }
        } catch (e: UnknownHostException) {
            e.printStackTrace()
            null
        }
    }
}
