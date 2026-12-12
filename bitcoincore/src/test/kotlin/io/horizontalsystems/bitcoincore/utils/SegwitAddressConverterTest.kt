package io.horizontalsystems.bitcoincore.utils

import io.horizontalsystems.bitcoincore.crypto.Bech32.Encoding
import io.horizontalsystems.bitcoincore.crypto.Bech32Segwit
import io.horizontalsystems.bitcoincore.exceptions.AddressFormatException
import io.horizontalsystems.bitcoincore.extensions.hexToByteArray
import io.horizontalsystems.bitcoincore.extensions.toHexString
import io.horizontalsystems.bitcoincore.models.P2mrAddress
import io.horizontalsystems.bitcoincore.models.SegWitV0Address
import io.horizontalsystems.bitcoincore.models.TaprootAddress
import io.horizontalsystems.bitcoincore.transactions.scripts.ScriptType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SegwitAddressConverterTest {

    // "tc" is the BIP-350 wrong-HRP vector: decode it with the testnet converter so the HRP check rejects it.
    private fun converter(address: String) =
        SegwitAddressConverter(address.substringBefore('1').lowercase().let { if (it == "tc") "tb" else it })

    private fun convert(address: String) = converter(address).convert(address)

    @Test
    fun convert_bip350ValidVectors_returnsTypeAndLockingScript() {
        mapOf(
            "BC1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KV8F3T4" to ("0014751e76e8199196d454941c45d1b3a323f1433bd6" to ScriptType.P2WPKH),
            "tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3q0sl5k7" to
                ("00201863143c14c5166804bd19203356da136c985678cd4d27a1b8c6329604903262" to ScriptType.P2WSH),
            "tb1qqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesrxh6hy" to
                ("0020000000c4a5cad46221b2a187905e5266362b99d5e91c6ce24d165dab93e86433" to ScriptType.P2WSH),
            "tb1pqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesf3hn0c" to
                ("5120000000c4a5cad46221b2a187905e5266362b99d5e91c6ce24d165dab93e86433" to ScriptType.P2TR),
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0" to
                ("512079be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798" to ScriptType.P2TR),
        ).forEach { (address, expected) ->
            val converted = convert(address)
            assertEquals(address, expected.second, converted.scriptType)
            assertEquals(address, expected.first, converted.lockingScript.toHexString())
            assertEquals(address, address.lowercase(), converted.stringValue)
        }
    }

    @Test
    fun convert_bip350InvalidVectors_throwsAddressFormatException() {
        listOf(
            "tc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq5zuyut",
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqh2y7hd", // v1 with Bech32
            "tb1z0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqglt7rf", // v2 with Bech32
            "BC1S0XLXVLHEMJA6C4DQV22UAPCTQUPFHLXM9H8Z3K2E72Q4K9HCZ7VQ54WELL", // v16 with Bech32
            "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kemeawh", // v0 with Bech32m
            "tb1q0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq24jc47", // v0 with Bech32m
            "bc1p38j9r5y49hruaue7wxjce0updqjuyyx0kh56v8s25huc6995vvpql3jow4",
            "BC130XLXVLHEMJA6C4DQV22UAPCTQUPFHLXM9H8Z3K2E72Q4K9HCZ7VQ7ZWS8R", // version 17
            "bc1pw5dgrnzv", // 1-byte program
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7v8n0nx0muaewav253zgeav", // 41-byte program
            "BC1QR508D6QEJXTDG4Y5R3ZARVARYV98GJ9P", // v0 16-byte program
            "tb1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq47Zagq",
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7v07qwwzcrf",
            "tb1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vpggkg4j",
            "bc1gmk9yu", // empty data
        ).forEach { address ->
            assertThrows(address, AddressFormatException::class.java) { convert(address) }
        }
    }

    // Well-formed per BIP-350, but no wallet can pay to these programs.
    @Test
    fun convert_validFormatWithoutDefinedProgram_throwsAddressFormatException() {
        listOf(
            "bc1pw508d6qejxtdg4y5r3zarvary0c5xw7kw508d6qejxtdg4y5r3zarvary0c5xw7kt5nd6y", // v1, 40 bytes
            "BC1SW50QGDZ25J", // v16, 2 bytes
            "bc1zw508d6qejxtdg4y5r3zarvaryvaxxpcs", // v2, 16 bytes
        ).forEach { address ->
            assertThrows(address, AddressFormatException::class.java) { convert(address) }
        }
    }

    @Test
    fun convert_bip360Vectors_roundTripsAddressAndScript() {
        mapOf(
            "bc1zc5jhzjnlf8pg4mdmhfuvqpvnr2quyd9j7mye5uly6psg9twghu4ssr0v9k" to
                "5220c525714a7f49c28aedbbba78c005931a81c234b2f6c99a73e4d06082adc8bf2b",
            "bc1z4vtegvwz35ak37me39tl4a2f045u3q7xlv0pek0czjpas7avjrxqz20g2y" to
                "5220ab179431c28d3b68fb798957faf5497d69c883c6fb1e1cd9f81483d87bac90cc",
            "bc1zej7kd3hhar76k3an5jr0t8fgyc47s4lnp4rh8uk4afrlwasuur3qzgewqq" to
                "5220ccbd66c6f7e8fdab47b3a486f59d28262be857f30d4773f2d5ea47f7761ce0e2",
        ).forEach { (address, scriptPubKey) ->
            val converted = convert(address)
            assertTrue(address, converted is P2mrAddress)
            assertEquals(address, ScriptType.P2MR, converted.scriptType)
            assertEquals(address, scriptPubKey, converted.lockingScript.toHexString())

            val program = scriptPubKey.hexToByteArray().copyOfRange(2, 34)
            assertEquals(address, converter(address).convert(program, ScriptType.P2MR).stringValue)
        }
    }

    @Test
    fun convertPayload_p2mrNot32Bytes_throwsAddressFormatException() {
        assertThrows(AddressFormatException::class.java) { SegwitAddressConverter("bc").convert(ByteArray(20), ScriptType.P2MR) }
    }

    @Test
    fun convertPayload_existingTypes_encodesBip350Vectors() {
        val converter = SegwitAddressConverter("bc")
        mapOf(
            "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4" to ("751e76e8199196d454941c45d1b3a323f1433bd6" to ScriptType.P2WPKH),
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0" to
                ("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798" to ScriptType.P2TR),
        ).forEach { (address, payload) ->
            assertEquals(address, converter.convert(payload.first.hexToByteArray(), payload.second).stringValue)
        }
    }

    @Test
    fun convert_litecoinHrp_parsesSegwit() {
        val converter = SegwitAddressConverter("ltc", acceptsBech32Taproot = true)
        val hash = "751e76e8199196d454941c45d1b3a323f1433bd6".hexToByteArray()

        val p2wpkh = converter.convert(converter.convert(hash, ScriptType.P2WPKH).stringValue)
        assertTrue(p2wpkh is SegWitV0Address && p2wpkh.scriptType == ScriptType.P2WPKH)
        assertTrue(converter.convert(converter.convert(TAPROOT_KEY, ScriptType.P2TR).stringValue) is TaprootAddress)
    }

    @Test
    fun convert_blockchairTaprootSpelling_acceptedOnlyWhenEnabledAndOnlyFor32Bytes() {
        val blockchairSpelling = bech32V1("ltc", TAPROOT_KEY)

        val accepted = SegwitAddressConverter("ltc", acceptsBech32Taproot = true).convert(blockchairSpelling)
        assertTrue(accepted is TaprootAddress)
        assertEquals(blockchairSpelling, accepted.stringValue)
        assertEquals("5120" + TAPROOT_KEY.toHexString(), accepted.lockingScript.toHexString())

        assertThrows(AddressFormatException::class.java) { SegwitAddressConverter("ltc").convert(blockchairSpelling) }
        assertThrows(AddressFormatException::class.java) {
            SegwitAddressConverter("ltc", acceptsBech32Taproot = true).convert(bech32V1("ltc", ByteArray(20)))
        }
    }

    private fun bech32V1(hrp: String, program: ByteArray) =
        Bech32Segwit.encode(hrp, Encoding.BECH32, byteArrayOf(1) + Bech32Segwit.convertBits(program, 0, program.size, 8, 5, true))

    private companion object {
        val TAPROOT_KEY = "79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798".hexToByteArray()
    }
}
