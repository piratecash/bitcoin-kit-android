package io.horizontalsystems.bitcoincore.models

import io.horizontalsystems.bitcoincore.core.TransactionDataSorterFactory
import io.horizontalsystems.bitcoincore.exceptions.AddressFormatException
import io.horizontalsystems.bitcoincore.exceptions.UnsupportedAddressTypeException
import io.horizontalsystems.bitcoincore.transactions.builder.MutableTransaction
import io.horizontalsystems.bitcoincore.transactions.builder.OutputSetter
import io.horizontalsystems.bitcoincore.utils.SegwitAddressConverter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

// Lifting the P2MR send block (part 2) must change these tests deliberately.
class AddressSendableTest {

    private val p2mr = SegwitAddressConverter("bc").convert("bc1zc5jhzjnlf8pg4mdmhfuvqpvnr2quyd9j7mye5uly6psg9twghu4ssr0v9k")
    private val program = ByteArray(32) { 7 }

    @Test
    fun transactionOutput_p2mrAddress_throwsUnsupportedAddressType() {
        assertThrows(UnsupportedAddressTypeException::class.java) { TransactionOutput(1_000, 0, p2mr) }
    }

    @Test
    fun transactionOutput_witnessV2To16ScriptUnderP2trLabel_throwsUnsupportedAddressType() {
        listOf(2, 16).forEach { version ->
            val mislabeled = TaprootAddress("hand-built", program, version)
            assertThrows("v$version", UnsupportedAddressTypeException::class.java) { TransactionOutput(1_000, 0, mislabeled) }
        }
    }

    @Test
    fun transactionOutput_supportedTypes_keepsScriptTypeAndAddress() {
        listOf(
            LegacyAddress("p2pkh", ByteArray(20) { 1 }, AddressType.PubKeyHash),
            LegacyAddress("p2sh", ByteArray(20) { 2 }, AddressType.ScriptHash),
            SegWitV0Address("p2wpkh", ByteArray(20) { 3 }, AddressType.PubKeyHash),
            SegWitV0Address("p2wsh", program, AddressType.ScriptHash),
            TaprootAddress("p2tr", program, 1),
        ).forEach { address ->
            val output = TransactionOutput(1_000, 0, address)
            assertArrayEquals(address.stringValue, address.lockingScript, output.lockingScript)
            assertEquals(address.stringValue, address.scriptType, output.scriptType)
            assertEquals(address.stringValue, output.address)
            assertArrayEquals(address.lockingScriptPayload, output.lockingScriptPayload)
        }
    }

    @Test
    fun setOutputs_p2mrRecipient_throwsUnsupportedAddressType() {
        val transaction = MutableTransaction().apply {
            recipientAddress = p2mr
            recipientValue = 1_000
        }

        assertThrows(UnsupportedAddressTypeException::class.java) {
            OutputSetter(TransactionDataSorterFactory()).setOutputs(transaction, TransactionDataSortType.None)
        }
    }

    @Test
    fun watchAddressPublicKey_p2mr_throws() {
        assertThrows(AddressFormatException::class.java) { WatchAddressPublicKey(program, p2mr.scriptType) }
    }
}
