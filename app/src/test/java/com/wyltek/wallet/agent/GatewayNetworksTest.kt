package com.wyltek.wallet.agent

import com.wyltek.wallet.core.model.AccountType
import com.wyltek.wallet.core.model.AddressFormatVersion
import com.wyltek.wallet.core.model.CkbAddress
import com.wyltek.wallet.core.model.LockScript
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount
import com.wyltek.wallet.data.repositoryActiveNetwork
import com.wyltek.wallet.data.repositoryProviderNetworks
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayNetworksTest {
    private fun account(network: NetworkType, address: String) = WalletAccount(
        id = "a-$address", name = "A", type = AccountType.CLASSIC, network = network,
        addresses = listOf(
            CkbAddress(address, LockScript(PrepaidGatewayMapping.SECP256K1_BLAKE160_CODE_HASH, "type", "0x" + "11".repeat(20)),
                network, AddressFormatVersion.CKB2021)
        ),
        createdAt = 0L
    )

    private val shop = account(NetworkType.MAINNET, "ckb1shop")
    private val play = account(NetworkType.TESTNET, "ckt1play")
    /** Token -> bound account address, as the token registry stores it. */
    private val registry = mapOf("tok-shop" to "ckb1shop", "tok-play" to "ckt1play", "tok-gone" to "ckb1deleted")
    private val asked = mutableListOf<NetworkType>()

    /**
     * The app-wide network is deliberately NOT an input: the selector has no way to see it.
     * [appWide] exists only to document each case's setting.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun selector(appWide: NetworkType) = TokenNetworkRouter(
        servedAccount = { token -> registry[token]?.let { addr -> listOf(shop, play).firstOrNull { a -> a.addresses.any { it.bech32m == addr } } } },
        nodeFor = { net -> asked.add(net); "node-$net" },
    )

    @Test fun networkIsTheBoundAccounts() {
        assertEquals(NetworkType.MAINNET, gatewayNetworkFor(shop))
        assertEquals(NetworkType.TESTNET, gatewayNetworkFor(play))
        assertNull(gatewayNetworkFor(null))
    }

    @Test fun mainnetTokenReadsMainnetWhileTheAppIsOnTestnet() = runTest {
        assertEquals("node-MAINNET", selector(appWide = NetworkType.TESTNET).forToken("tok-shop"))
        assertEquals(listOf(NetworkType.MAINNET), asked)
    }

    @Test fun testnetTokenReadsTestnetWhileTheAppIsOnMainnet() = runTest {
        assertEquals("node-TESTNET", selector(appWide = NetworkType.MAINNET).forToken("tok-play"))
        assertEquals(listOf(NetworkType.TESTNET), asked)
    }

    @Test fun tokenWithoutAKnownAccountIsRefused() = runTest {
        assertNull(selector(appWide = NetworkType.MAINNET).forToken("tok-gone"))
        assertNull(selector(appWide = NetworkType.MAINNET).forToken("tok-unregistered"))
        assertTrue(asked.isEmpty())
    }

    @Test fun pinnedRepositoryRegistersOnlyItsOwnNetworkSoFailoverCannotCross() {
        assertEquals(listOf(NetworkType.MAINNET), repositoryProviderNetworks(NetworkType.MAINNET))
        assertEquals(listOf(NetworkType.TESTNET), repositoryProviderNetworks(NetworkType.TESTNET))
        assertEquals(listOf(NetworkType.TESTNET, NetworkType.MAINNET), repositoryProviderNetworks(null))
    }

    @Test fun pinnedRepositoryIgnoresTheSavedAppNetwork() {
        assertEquals(NetworkType.MAINNET, repositoryActiveNetwork(pinned = NetworkType.MAINNET, saved = NetworkType.TESTNET))
        assertEquals(NetworkType.TESTNET, repositoryActiveNetwork(pinned = NetworkType.TESTNET, saved = NetworkType.MAINNET))
        assertEquals(NetworkType.MAINNET, repositoryActiveNetwork(pinned = null, saved = NetworkType.MAINNET))
    }
}
