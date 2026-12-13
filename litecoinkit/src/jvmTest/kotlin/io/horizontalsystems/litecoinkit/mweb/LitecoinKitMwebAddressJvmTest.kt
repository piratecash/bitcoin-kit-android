package io.horizontalsystems.litecoinkit.mweb

import io.horizontalsystems.litecoinkit.LitecoinKit
import io.horizontalsystems.litecoinkit.mweb.address.InMemoryMwebAddressStorage
import io.horizontalsystems.litecoinkit.mweb.address.MwebAddressCodec
import io.horizontalsystems.litecoinkit.mweb.address.MwebAddressPool
import io.horizontalsystems.litecoinkit.mweb.daemon.MwebDaemonConfig
import io.horizontalsystems.litecoinkit.mweb.daemon.MwebdKmpDaemonClientFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.security.SecureRandom

class LitecoinKitMwebAddressJvmTest {

    @Test
    fun mwebReceiveAddress_randomSeed_equalsAddressPoolReceiveAddress() {
        val seed = ByteArray(64).also(SecureRandom()::nextBytes)
        val networkType = LitecoinKit.NetworkType.MainNet
        val dataDirectory = Files.createTempDirectory("litecoinkit-mweb-address-").toFile()
        val daemonClient = MwebdKmpDaemonClientFactory.create(
            MwebDaemonConfig(
                networkType = networkType,
                accountKeys = MwebKeyManager(seed).accountKeys(),
                peerAddress = null,
                dataDir = dataDirectory,
                restoreHeight = 0,
            )
        )
        try {
            daemonClient.start(30_000)
            val pool = MwebAddressPool(MwebAddressCodec(networkType), daemonClient, InMemoryMwebAddressStorage())

            assertEquals(pool.receiveAddress(), LitecoinKit.mwebReceiveAddress(seed))
        } finally {
            daemonClient.stop()
            dataDirectory.deleteRecursively()
        }
    }
}
