package io.horizontalsystems.bitcoincore.rbf

import io.horizontalsystems.bitcoincore.DustCalculator
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.core.PluginManager
import io.horizontalsystems.bitcoincore.managers.PublicKeyManager
import io.horizontalsystems.bitcoincore.managers.UnspentOutputProvider
import io.horizontalsystems.bitcoincore.models.Address
import io.horizontalsystems.bitcoincore.models.AddressType
import io.horizontalsystems.bitcoincore.models.FeeRate
import io.horizontalsystems.bitcoincore.models.LegacyAddress
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.models.SegWitV0Address
import io.horizontalsystems.bitcoincore.models.TaprootAddress
import io.horizontalsystems.bitcoincore.models.Transaction
import io.horizontalsystems.bitcoincore.models.TransactionInput
import io.horizontalsystems.bitcoincore.models.TransactionMetadata
import io.horizontalsystems.bitcoincore.models.TransactionOutput
import io.horizontalsystems.bitcoincore.models.TransactionType
import io.horizontalsystems.bitcoincore.rbf.ReplacementTransactionBuilder.BuildError
import io.horizontalsystems.bitcoincore.serializers.BaseTransactionSerializer
import io.horizontalsystems.bitcoincore.storage.FullTransactionInfo
import io.horizontalsystems.bitcoincore.storage.InputWithPreviousOutput
import io.horizontalsystems.bitcoincore.storage.UnspentOutput
import io.horizontalsystems.bitcoincore.transactions.TransactionConflictsResolver
import io.horizontalsystems.bitcoincore.transactions.TransactionSizeCalculator
import io.horizontalsystems.bitcoincore.transactions.builder.LockTimeSetter
import io.horizontalsystems.bitcoincore.transactions.builder.MutableTransaction
import io.horizontalsystems.bitcoincore.transactions.extractors.TransactionMetadataExtractor
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import io.horizontalsystems.bitcoincore.utils.IAddressConverter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class ReplacementTransactionBuilderTest {

    private val storage = mock<IStorage>()
    private val unspentOutputProvider = mock<UnspentOutputProvider>()
    private val publicKeyManager = mock<IPublicKeyManager>()
    private val pluginManager = mock<PluginManager>()
    private val sizeCalculator = TransactionSizeCalculator()
    private val serializer = BaseTransactionSerializer()
    private val addressConverter = mock<IAddressConverter>()
    private val changeKey = PublicKey().apply {
        path = NEW_CHANGE_PATH
        external = false
    }
    private val changeAddress = SegWitV0Address("new-change-address", ByteArray(20) { 7 }, AddressType.PubKeyHash)

    private val builder = newBuilder(ScriptType.P2WPKH)

    private fun newBuilder(
        changeScriptType: ScriptType,
        incrementalRelayFeeRate: FeeRate = FeeRate.perVByte(1)
    ) = ReplacementTransactionBuilder(
        storage = storage,
        sizeCalculator = sizeCalculator,
        dustCalculator = DustCalculator(DUST_RELAY_TX_FEE, sizeCalculator),
        metadataExtractor = mock<TransactionMetadataExtractor>(),
        pluginManager = pluginManager,
        unspentOutputProvider = unspentOutputProvider,
        publicKeyManager = publicKeyManager,
        conflictsResolver = mock<TransactionConflictsResolver>(),
        transactionSerializer = serializer,
        lockTimeSetter = mock<LockTimeSetter>(),
        transactionVersion = 2,
        addressConverter = addressConverter,
        changeScriptType = changeScriptType,
        incrementalRelayFeeRate = incrementalRelayFeeRate
    )

    private val cancelAddress = LegacyAddress("address", ByteArray(20), AddressType.PubKeyHash)

    @Test
    fun minSpeedUpFeeRate_noDescendants_isOriginalRatePlusIncrement() {
        givenQaTransaction()

        assertEquals(FeeRate(4033), builder.minSpeedUpFeeRate(TX_HASH))
    }

    @Test
    fun minSpeedUpFeeRate_withDescendant_coversAllReplacedFees() {
        givenQaTransaction(descendantFee = 500)

        // 831 + 500 + 277 = 1608 sat for 277 vB.
        assertEquals(FeeRate(5802), builder.minSpeedUpFeeRate(TX_HASH))
    }

    @Test
    fun minSpeedUpFeeRate_passedToBuilder_isPaidUnchanged() {
        givenLargeChange()
        val feeRate = builder.minSpeedUpFeeRate(TX_HASH)

        val replacement = speedUp(feeRate)

        assertEquals(277L, replacement.size)
        assertEquals(feeRate.fee(277), replacement.fee)
        assertEquals(speedUp().fee, replacement.fee)
    }

    @Test
    fun minSpeedUpFeeRate_withDescendantAndExtraInput_paysOnlyWhatIsRequired() {
        givenOriginal(listOf(10_000), recipient = 9500, change = 359, descendantFee = 500, spareUtxo = listOf(330))

        // 141 + 500 + 178 = 819 sat for 178 vB, while the minimum taken from 141 vB would ask for 988.
        assertEquals(830L, speedUp(builder.minSpeedUpFeeRate(TX_HASH)).fee)
    }

    @Test
    fun cancelInfo_spareUtxo_rangeEndsAtEverythingSpendable() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE, spareUtxo = listOf(500))

        assertEquals(1077L..2517L, cancelFeeRange())
    }

    @Test
    fun cancelInfo_floorAboveEverythingSpendable_returnsNull() {
        givenOriginal(inputs = listOf(900), recipient = 600)

        assertNull(builder.cancelInfo(TX_HASH, cancelAddress))
    }

    @Test
    fun speedUp_nothingToPayWith_throwsUnableToReplace() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE)

        assertThrows(BuildError.UnableToReplace::class.java) { speedUp() }
    }

    @Test
    fun speedUp_spareUtxoCannotCoverOwnSize_throwsUnableToReplace() {
        givenOriginal(inputs = TEN_INPUTS, recipient = 9000, spareUtxo = listOf(750))

        assertThrows(BuildError.UnableToReplace::class.java) { speedUp() }
    }

    @Test
    fun speedUp_spareUtxoCostsMoreThanItAdds_leavesItAlone() {
        givenTenInputsWithCheapSpareUtxo()

        val replacement = speedUp(FeeRate(2429))

        assertEquals(1754L, replacement.fee)
        assertEquals(10, replacement.inputsToSign.size)
        assertThrows(BuildError.UnableToReplace::class.java) { speedUp(FeeRate(2430)) }
    }

    @Test
    fun speedUp_spareUtxoWorthItsInput_raisesHighestPayableRate() {
        givenOriginal(inputs = TEN_INPUTS, recipient = 8246, change = 754, spareUtxo = listOf(5000, 30))

        val replacement = speedUp(FeeRate(8549))

        assertEquals(6754L, replacement.fee)
        assertEquals(11, replacement.inputsToSign.size)
        assertThrows(BuildError.UnableToReplace::class.java) { speedUp(FeeRate(8550)) }
    }

    @Test
    fun speedUp_sentToSelf_keepsLargestOutput() {
        givenOriginal(QA_INPUTS, QA_RECIPIENT, QA_CHANGE, recipientPath = OWN_PATH)

        val replacement = speedUp()

        assertEquals(1306L, replacement.fee)
        assertEquals(listOf(QA_RECIPIENT), replacement.outputs.map { it.value })
    }

    @Test
    fun speedUp_sentToSelfWithMemo_keepsPayment() {
        givenOriginal(listOf(10_000), recipient = 5000, change = 4000, recipientPath = OWN_PATH, extraOutputs = listOf(memoOutput()))

        val replacement = speedUp()

        assertEquals(5000L, replacement.outputs.single { it.publicKeyPath == OWN_PATH }.value)
        assertTrue(replacement.changeOutputValue < 4000)
    }

    @Test
    fun speedUp_reduceSentToSelfWithMemo_throwsUnableToReplace() {
        givenOriginal(listOf(10_000), recipient = 9800, recipientPath = OWN_PATH, extraOutputs = listOf(memoOutput()))

        assertCannotReduceRecipient()
    }

    @Test
    fun speedUp_rateBelowFloor_isLiftedToFloor() {
        givenLargeChange()

        assertEquals(1118L, speedUp(FeeRate(4032)).fee)
    }

    @Test
    fun speedUp_qaCaseAtFloor_dropsDustChangeKeepsRecipient() {
        givenQaTransaction()

        val replacement = speedUp()

        assertEquals(1306L, replacement.fee)
        assertEquals(listOf(QA_RECIPIENT), replacement.outputs.map { it.value })
    }

    @Test
    fun speedUp_largeChange_reducesChangeToExactFloor() {
        givenLargeChange()

        val replacement = speedUp()

        assertEquals(1118L, replacement.fee)
        assertEquals(QA_RECIPIENT, replacement.recipientOutputValue)
        assertEquals(15_625L, replacement.changeOutputValue)
    }

    @Test
    fun speedUp_extraInputGrowsSize_feeCoversLargerSize() {
        givenOriginal(inputs = listOf(1349, 1003, 310), recipient = QA_RECIPIENT, change = 574, spareUtxo = listOf(300))

        val replacement = speedUp()

        assertEquals(4, replacement.inputsToSign.size)
        assertEquals(1392L, replacement.fee)
        assertEquals(QA_RECIPIENT, replacement.recipientOutputValue)
        assertEquals(313L, replacement.changeOutputValue)
    }

    @Test
    fun speedUp_extraInputCostsMoreThanDroppingChange_picksCheaperCandidate() {
        givenOriginal(inputs = TEN_INPUTS, recipient = 8200, change = 800, spareUtxo = listOf(450))

        val replacement = speedUp()

        assertEquals(1800L, replacement.fee)
        assertEquals(10, replacement.inputsToSign.size)
    }

    @Test
    fun speedUp_requestedRateAboveFloor_isPaidExactly() {
        givenLargeChange()

        val replacement = speedUp(FeeRate.perVByte(5))

        assertEquals(5L * 277, replacement.fee)
        assertEquals(15_358L, replacement.changeOutputValue)
    }

    @Test
    fun speedUp_requestedRateNeedsExtraInput_holdsForLargerSize() {
        givenOriginal(inputs = listOf(1349, 1003, 310), recipient = QA_RECIPIENT, change = 574, spareUtxo = listOf(100_000))

        val replacement = speedUp(FeeRate.perVByte(6))

        assertEquals(345L, replacement.size)
        assertEquals(6L * 345, replacement.fee)
        assertEquals(99_335L, replacement.changeOutputValue)
    }

    @Test
    fun speedUp_originalRateExceedsAbsoluteFloor_paysAboveOriginalRate() {
        givenOriginal(inputs = listOf(2724, 1003, 500), recipient = QA_RECIPIENT, change = 200, spareUtxo = listOf(1200))

        val replacement = speedUp()

        assertEquals(3833L, replacement.fee)
        assertEquals(337L, replacement.changeOutputValue)
        assertFeeRateAbove(replacement, originalFee = 2770, originalSize = 277)
    }

    @Test
    fun speedUp_taprootSpareUtxo_paysStrictlyHigherRate() {
        val taprootAddress = TaprootAddress("taproot-change-address", ByteArray(32) { 7 }, 1)
        givenOriginal(inputs = listOf(11_110), recipient = 10_000, spareUtxo = listOf(100_000), scriptType = ScriptType.P2TR)
        whenever(addressConverter.convert(changeKey, ScriptType.P2TR)).thenReturn(taprootAddress)

        val replacement = speedUp(builder = newBuilder(ScriptType.P2TR))

        assertEquals(212L, replacement.size)
        assertEquals(2352L, replacement.fee)
        assertNewChangeOutput(replacement, value = 98_758, taprootAddress)
        assertFeeRateAbove(replacement, originalFee = 1110, originalSize = 111)
    }

    @Test
    fun speedUp_legacySignaturesTwoBytesShort_paysAboveRealRate() {
        val legacyAddress = givenLegacyChangeAddress()
        val legacyChangeBuilder = newBuilder(ScriptType.P2PKH)
        givenOriginal(inputs = listOf(58_499, 58_500), recipient = 100_000, spareUtxo = listOf(100_000), scriptType = ScriptType.P2PKH)

        val replacement = speedUp(builder = legacyChangeBuilder)

        assertEquals(FeeRate(52_202), legacyChangeBuilder.minSpeedUpFeeRate(TX_HASH))
        assertEquals(522L, replacement.size)
        assertEquals(27_250L, replacement.fee)
        assertNewChangeOutput(replacement, value = 89_749, legacyAddress)
        assertFeeRateAbove(replacement, originalFee = 16_999, originalSize = 340 - 2 * 2)
    }

    @Test
    fun speedUp_witnessOriginal_marginRaisesFloor() {
        givenOriginal(inputs = listOf(3000, 2000), recipient = 1930, change = 1000)

        val replacement = speedUp()

        assertEquals(11L * 209, replacement.fee)
        assertEquals(771L, replacement.changeOutputValue)
        assertFeeRateAbove(replacement, originalFee = 2070, originalSize = 207)
    }

    @Test
    fun speedUp_spareUtxoBelowMarginFloor_throwsUnableToReplace() {
        // 1760 + 930 sat would pay the floor of a rate counted without the signature margin.
        givenOriginal(inputs = listOf(3000, 2000), recipient = 3240, spareUtxo = listOf(930))

        assertThrows(BuildError.UnableToReplace::class.java) { speedUp() }
    }

    @Test
    fun speedUp_peerFetchedWitnessOriginal_paysNormalFloor() {
        // The fixture stores no witness and segwit = false, as a transaction fetched from a peer does.
        givenOriginal(inputs = listOf(16_410), recipient = 10_000, change = 5000)

        val replacement = speedUp()

        assertEquals(1562L, replacement.fee)
        assertEquals(4848L, replacement.changeOutputValue)
    }

    @Test
    fun speedUp_fractionalOriginalRate_paysStrictlyHigherRate() {
        givenOriginal(inputs = listOf(2000, 1000, 680), recipient = 1000, spareUtxo = listOf(100_000))

        val replacement = speedUp()

        assertEquals(4151L, replacement.fee)
        assertNewChangeOutput(replacement, value = 98_529, changeAddress)
        assertFeeRateAbove(replacement, originalFee = 2680, originalSize = 246)
    }

    @Test
    fun speedUp_originalBelowOneSatPerVByte_addsOnlyNetworkIncrement() {
        givenOriginal(inputs = listOf(20_000), recipient = 10_000, change = 9929)

        assertEquals(86L, speedUp(builder = newBuilder(ScriptType.P2WPKH, FeeRate(100))).fee)
        assertEquals(213L, speedUp().fee)
    }

    @Test
    fun speedUp_withDescendant_feeCoversAllReplacedFeesAndOwnSize() {
        givenQaTransaction(descendantFee = 500, spareUtxo = listOf(800))

        assertEquals(QA_FEE + 500 + 345, speedUp().fee)
    }

    @Test
    fun speedUp_noChangeLargeSpareUtxo_returnsRestAsChange() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE, spareUtxo = listOf(100_000))

        val replacement = speedUp()

        assertEquals(1525L, replacement.fee)
        assertEquals(1732L, replacement.recipientOutputValue)
        assertNewChangeOutput(replacement, value = 99_306, changeAddress)
        assertEquals(102_563L, replacement.inputsToSign.sumOf { it.previousOutput.value })
        assertEquals(102_563L - 1525, replacement.outputs.sumOf { it.value })
    }

    @Test
    fun speedUp_newChangeType_floorUsesItsSize() {
        val legacyAddress = givenLegacyChangeAddress()
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE, spareUtxo = listOf(100_000))

        val replacement = speedUp(builder = newBuilder(ScriptType.P2PKH))

        assertEquals(1539L, replacement.fee)
        assertNewChangeOutput(replacement, value = 99_292, legacyAddress)
    }

    @Test
    fun speedUp_spareUtxoRestBelowDust_keepsItInFee() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE, spareUtxo = listOf(600))

        val replacement = speedUp()

        assertEquals(1431L, replacement.fee)
        assertEquals(listOf(1732L), replacement.outputs.map { it.value })
        verify(publicKeyManager, never()).changePublicKey()
    }

    @Test
    fun speedUp_spareUtxoRestEqualsNewOutputCost_addsNoZeroValueOutput() {
        givenOriginal(inputs = TEN_INPUTS, recipient = 9000, spareUtxo = listOf(975))

        val replacement = speedUp()

        assertEquals(1975L, replacement.fee)
        assertEquals(listOf(9000L), replacement.outputs.map { it.value })
        verify(publicKeyManager, never()).changePublicKey()
    }

    @Test
    fun speedUp_smallChangeWithSpareUtxo_raisesExistingChange() {
        givenOriginal(inputs = listOf(875, 1003, 310), recipient = QA_RECIPIENT, change = 100, spareUtxo = listOf(100_000))

        val replacement = speedUp()

        assertEquals(1392L, replacement.fee)
        assertEquals(QA_RECIPIENT, replacement.recipientOutputValue)
        assertEquals(99_539L, replacement.changeOutputValue)
        assertEquals(2, replacement.outputs.size)
    }

    @Test
    fun speedUp_fractionalRequestedRate_paysExactlyRequested() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE, spareUtxo = listOf(100_000))

        val replacement = speedUp(FeeRate(14_492))

        assertEquals(5000L, replacement.fee)
        assertNewChangeOutput(replacement, value = 95_831, changeAddress)
    }

    @Test
    fun speedUp_noSpareUtxo_doesNotRequestChangeKey() {
        givenQaTransaction()

        assertEquals(1306L, speedUp().fee)
        verify(publicKeyManager, never()).changePublicKey()
    }

    @Test
    fun speedUp_existingChangeAbsorbsRest_doesNotRequestChangeKey() {
        givenOriginal(inputs = listOf(1349, 1003, 310), recipient = QA_RECIPIENT, change = 574, spareUtxo = listOf(100_000))

        val replacement = speedUp()

        assertEquals(4, replacement.inputsToSign.size)
        assertEquals(1392L, replacement.fee)
        assertEquals(100_013L, replacement.changeOutputValue)
        verify(publicKeyManager, never()).changePublicKey()
    }

    @Test
    fun speedUp_spareUtxoWithoutSurplus_doesNotRequestChangeKey() {
        givenOriginal(inputs = TEN_INPUTS, recipient = 9000, spareUtxo = listOf(900))

        val replacement = speedUp()

        assertEquals(1900L, replacement.fee)
        assertEquals(listOf(9000L), replacement.outputs.map { it.value })
        verify(publicKeyManager, never()).changePublicKey()
    }

    @Test
    fun speedUp_cheapSpareUtxoBeforeLargeOne_staysKeyFree() {
        givenOriginal(inputs = TEN_INPUTS, recipient = 8700, change = 300, spareUtxo = listOf(100_000, 560))

        val replacement = speedUp()

        assertEquals(1860L, replacement.fee)
        assertEquals(11, replacement.inputsToSign.size)
        assertEquals(listOf(8700L), replacement.outputs.map { it.value })
        verify(publicKeyManager, never()).changePublicKey()
    }

    @Test
    fun speedUp_noChangeKeyAvailable_failsInsteadOfBurningUtxo() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE, spareUtxo = listOf(100_000))
        whenever(publicKeyManager.changePublicKey()).thenAnswer { throw PublicKeyManager.Error.NoUnusedPublicKey }

        assertThrows(PublicKeyManager.Error.NoUnusedPublicKey::class.java) { speedUp() }
    }

    @Test
    fun speedUp_onlyLargerCoinPays_findsItAndKeepsRecipient() {
        givenOriginal(inputs = listOf(10_000), recipient = 9890, spareUtxo = listOf(300, 1700))

        val replacement = speedUp(FeeRate.perVByte(10), reduceRecipient = true)

        assertEquals(listOf(1700L, 10_000L), replacement.inputsToSign.map { it.previousOutput.value })
        assertEquals(listOf(9890L), replacement.outputs.map { it.value })
    }

    @Test
    fun speedUp_twoCoinsPayButNotAllThree_findsThem() {
        givenOriginal(inputs = listOf(10_111), recipient = 10_000, spareUtxo = listOf(350, 574, 1577), scriptType = ScriptType.P2TR)

        val replacement = speedUp(FeeRate.perVByte(10), builder = newBuilder(ScriptType.P2TR))

        assertEquals(setOf(1577L, 574L, 10_111L), replacement.inputsToSign.map { it.previousOutput.value }.toSet())
        assertEquals(2262L, replacement.fee)
    }

    @Test
    fun speedUp_timeLockedCoinIsLargerButHeavier_picksOrdinaryCoin() {
        givenOriginal(inputs = listOf(10_000), recipient = 8496, scriptType = ScriptType.P2PKH)
        givenSpareOutputs(
            output(600, INPUT_PATH, ScriptType.P2PKH),
            output(1600, INPUT_PATH, ScriptType.P2PKH),
            output(1650, INPUT_PATH, ScriptType.P2SH).apply { redeemScript = ByteArray(31) }
        )

        val replacement = speedUp(FeeRate.perVByte(9), builder = newBuilder(ScriptType.P2PKH))

        assertEquals(listOf(1600L, 10_000L), replacement.inputsToSign.map { it.previousOutput.value })
        assertEquals(3104L, replacement.fee)
    }

    @Test
    fun speedUp_smallCoinPaysOnlyWithoutChange_largeCoinCostsLess() {
        givenOriginal(inputs = listOf(10_000), recipient = 9989, spareUtxo = listOf(304, 10_000))

        val replacement = speedUp(FeeRate(1110))

        assertEquals(232L, replacement.fee)
        assertNewChangeOutput(replacement, value = 9779, changeAddress)
    }

    @Test
    fun speedUp_reduceRecipientAllowed_surchargeComesFromRecipient() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE)

        val replacement = speedUp(reduceRecipient = true)

        assertEquals(1088L, replacement.fee)
        assertEquals(listOf(1475L), replacement.outputs.map { it.value })
        assertEquals(QA_INPUTS, replacement.inputsToSign.map { it.previousOutput.value })
    }

    @Test
    fun speedUp_reduceRecipientWithTinyChange_absorbsChangeFirst() {
        givenOriginal(inputs = listOf(875, 1003, 310), recipient = QA_RECIPIENT, change = 100)

        val replacement = speedUp(reduceRecipient = true)

        assertEquals(QA_FEE + 246, replacement.fee)
        assertEquals(listOf(1111L), replacement.outputs.map { it.value })
    }

    @Test
    fun speedUp_reduceRecipientBelowDust_throwsUnableToReplace() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE)

        assertCannotReduceRecipient(FeeRate(9500))
    }

    @Test
    fun speedUp_reduceRecipientExactlyToDust_isAllowed() {
        givenOriginal(listOf(1400), recipient = 1290)

        assertEquals(listOf(294L), speedUp(FeeRate(10_050), reduceRecipient = true).outputs.map { it.value })
    }

    @Test
    fun speedUp_reduceRecipientOfSeveral_throwsUnableToReplace() {
        givenOriginal(inputs = listOf(10_000), recipient = 5000, extraOutputs = listOf(output(4800)))

        assertCannotReduceRecipient()
    }

    @Test
    fun speedUp_reduceRecipientWithMemo_throwsUnableToReplace() {
        givenOriginal(inputs = listOf(10_000), recipient = 9800, extraOutputs = listOf(memoOutput()))

        assertCannotReduceRecipient()
    }

    @Test
    fun speedUp_reduceTimeLockedRecipient_throwsUnableToReplace() {
        givenOriginal(inputs = listOf(10_000), recipient = 9800, recipientPluginId = 1)

        assertCannotReduceRecipient()
    }

    @Test
    fun speedUp_unknownOutputScript_throwsUnableToReplace() {
        val pegIn = output(5000, scriptType = ScriptType.UNKNOWN)
        givenOriginal(inputs = listOf(10_000), recipient = 1000, change = 3800, extraOutputs = listOf(pegIn))

        assertThrows(BuildError.UnableToReplace::class.java) { speedUp() }
    }

    @Test
    fun speedUp_blockLockFreeSequence_setsDisableBitAndKeepsGrowing() {
        givenOriginal(inputs = QA_INPUTS, recipient = 1000, change = 1000, sequences = listOf(0, 0x80000001, 0xffffffff))

        assertEquals(listOf(0x80000001, 0x80000002, 0xffffffff), speedUp().inputsToSign.map { it.input.sequence })
    }

    @Test
    fun speedUp_timeLockedInput_keepsPluginSequence() {
        givenOriginal(inputs = listOf(10_000), recipient = 1000, change = 8800, inputPluginId = 1)
        whenever(pluginManager.incrementedSequence(any())).thenReturn(PLUGIN_SEQUENCE)

        assertEquals(PLUGIN_SEQUENCE, speedUp().inputsToSign.single().input.sequence)
    }

    @Test
    fun cancel_minFeeBelowFloor_throwsFeeTooLow() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE)

        assertThrows(BuildError.FeeTooLow::class.java) { cancel(minFee = 1076) }
    }

    @Test
    fun cancel_atFloor_feeCoversReplacement() {
        givenOriginal(inputs = QA_INPUTS, recipient = QA_RECIPIENT + QA_CHANGE)

        assertEquals(1101L, cancel(cancelFeeRange().first).fee)
    }

    @Test
    fun cancel_withSpareUtxo_returnsRestToOwnOutput() {
        givenOriginal(inputs = listOf(312, 1003, 310), recipient = 794, spareUtxo = listOf(1000))

        val replacement = cancel(cancelFeeRange().first)

        assertEquals(1402L, replacement.fee)
        assertEquals(listOf(1223L), replacement.outputs.map { it.value })
        assertArrayEquals(cancelAddress.lockingScript, replacement.outputs.single().lockingScript)
    }

    private fun assertCannotReduceRecipient(feeRate: FeeRate = FeeRate.perVByte(10)) {
        assertThrows(BuildError.UnableToReplace::class.java) { speedUp(feeRate, reduceRecipient = true) }
    }

    private fun assertFeeRateAbove(replacement: MutableTransaction, originalFee: Long, originalSize: Long) {
        assertTrue(replacement.fee * originalSize > originalFee * replacement.size)
    }

    private fun assertNewChangeOutput(replacement: MutableTransaction, value: Long, address: Address) {
        val output = replacement.outputs.single { it.publicKeyPath == NEW_CHANGE_PATH }

        assertEquals(value, output.value)
        assertArrayEquals(address.lockingScript, output.lockingScript)
        assertArrayEquals(address.lockingScriptPayload, output.lockingScriptPayload)
        assertEquals(address.stringValue, output.address)
        assertEquals(address.scriptType, output.scriptType)
        assertTrue(output.changeOutput)
        verify(publicKeyManager).changePublicKey()
    }

    private fun givenQaTransaction(descendantFee: Long = 0, spareUtxo: List<Long> = emptyList()) =
        givenOriginal(QA_INPUTS, QA_RECIPIENT, QA_CHANGE, descendantFee, spareUtxo)

    private fun givenTenInputsWithCheapSpareUtxo() =
        givenOriginal(inputs = TEN_INPUTS, recipient = 8246, change = 754, spareUtxo = listOf(30))

    private fun givenLargeChange() =
        givenOriginal(inputs = listOf(10_000, 5_000, 3_000), recipient = QA_RECIPIENT, change = 15_912)

    private fun givenLegacyChangeAddress() =
        LegacyAddress("legacy-change-address", ByteArray(20) { 7 }, AddressType.PubKeyHash).also {
            whenever(addressConverter.convert(changeKey, ScriptType.P2PKH)).thenReturn(it)
        }

    private fun givenSpareOutputs(vararg outputs: TransactionOutput) {
        whenever(unspentOutputProvider.getConfirmedSpendableUtxo(any())).thenReturn(
            outputs.map { UnspentOutput(it, PublicKey(), Transaction(), null) }
        )
    }

    private fun givenOriginal(
        inputs: List<Long>,
        recipient: Long,
        change: Long? = null,
        descendantFee: Long = 0,
        spareUtxo: List<Long> = emptyList(),
        recipientPath: String? = null,
        scriptType: ScriptType = ScriptType.P2WPKH,
        extraOutputs: List<TransactionOutput> = emptyList(),
        recipientPluginId: Byte? = null,
        inputPluginId: Byte? = null,
        sequences: List<Long> = inputs.map { 0 }
    ) {
        val outputs = listOfNotNull(
            output(recipient, recipientPath, scriptType).apply { pluginId = recipientPluginId },
            change?.let { output(it, CHANGE_PATH, scriptType) }
        ) + extraOutputs
        val original = fullTransactionInfo(
            inputs = inputs.zip(sequences) { value, sequence ->
                input(output(value, INPUT_PATH, scriptType).apply { pluginId = inputPluginId }, sequence)
            },
            outputs = outputs,
            fee = inputs.sum() - outputs.sumOf { it.value }
        )
        val descendants = if (descendantFee > 0) listOf(fullTransactionInfo(emptyList(), emptyList(), descendantFee)) else emptyList()

        whenever(storage.getFullTransactionInfo(any<ByteArray>())).thenReturn(original)
        whenever(storage.getDescendantTransactionsFullInfo(any())).thenReturn(listOf(original) + descendants)
        whenever(publicKeyManager.getPublicKeyByPath(any())).thenReturn(PublicKey())
        whenever(publicKeyManager.changePublicKey()).thenReturn(changeKey)
        whenever(addressConverter.convert(changeKey, ScriptType.P2WPKH)).thenReturn(changeAddress)
        givenSpareOutputs(*spareUtxo.map { output(it, INPUT_PATH, scriptType) }.toTypedArray())
    }

    private fun fullTransactionInfo(inputs: List<InputWithPreviousOutput>, outputs: List<TransactionOutput>, fee: Long) =
        FullTransactionInfo(
            block = null,
            header = Transaction(2, 0),
            inputs = inputs,
            outputs = outputs,
            metadata = TransactionMetadata(ByteArray(32)).apply {
                this.fee = fee
                type = TransactionType.Outgoing
            },
            transactionSerializer = serializer
        )

    private fun input(previousOutput: TransactionOutput, sequence: Long) =
        InputWithPreviousOutput(TransactionInput(ByteArray(32), 0, sequence = sequence), previousOutput)

    private fun output(value: Long, path: String? = null, scriptType: ScriptType = ScriptType.P2WPKH) =
        TransactionOutput(value, 0, ByteArray(22), scriptType).apply {
            transactionHash = ByteArray(32)
            publicKeyPath = path
            changeOutput = path == CHANGE_PATH
        }

    private fun memoOutput() = output(0, scriptType = ScriptType.NULL_DATA)

    /** The default rate asks for the cheapest replacement nodes accept. */
    private fun speedUp(
        feeRate: FeeRate = FeeRate.ZERO,
        reduceRecipient: Boolean = false,
        builder: ReplacementTransactionBuilder = this.builder
    ) = builder.replacementTransaction(TX_HASH, ReplacementType.SpeedUp(feeRate, reduceRecipient)).first

    private fun cancel(minFee: Long) =
        builder.replacementTransaction(TX_HASH, ReplacementType.Cancel(cancelAddress, PublicKey(), minFee)).first

    private fun cancelFeeRange() = requireNotNull(builder.cancelInfo(TX_HASH, cancelAddress)).feeRange

    private val MutableTransaction.fee: Long
        get() = inputsToSign.sumOf { it.previousOutput.value } - outputs.sumOf { it.value }

    private val MutableTransaction.size: Long
        get() = sizeCalculator.transactionSize(inputsToSign.map { it.previousOutput }, outputs)

    private val MutableTransaction.recipientOutputValue: Long
        get() = outputs.single { it.publicKeyPath == null }.value

    private val MutableTransaction.changeOutputValue: Long
        get() = outputs.single { it.changeOutput }.value

    private companion object {
        const val TX_HASH = "abababababababababababababababababababababababababababababababab"
        const val DUST_RELAY_TX_FEE = 3000
        const val INPUT_PATH = "0/0/0"
        const val OWN_PATH = "0/0/1"
        const val CHANGE_PATH = "0/1/0"
        const val NEW_CHANGE_PATH = "0/1/7"
        const val PLUGIN_SEQUENCE = 0x00c00001L

        // All-P2WPKH original: 3 inputs, 2 outputs, 277 vB.
        val QA_INPUTS = listOf(1250L, 1003L, 310L)
        const val QA_RECIPIENT = 1257L
        const val QA_CHANGE = 475L
        const val QA_FEE = 831L

        val TEN_INPUTS = List(10) { 1000L }
    }
}
