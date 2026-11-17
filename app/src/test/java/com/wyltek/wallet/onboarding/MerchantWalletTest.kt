package com.wyltek.wallet.onboarding

import com.wyltek.wallet.core.model.AccountType
import com.wyltek.wallet.core.model.NetworkType
import org.junit.Assert.assertEquals
import org.junit.Test

class MerchantWalletTest {
    @Test fun planIsClassicOnMainnet() {
        assertEquals(WalletCreationPlan(AccountType.CLASSIC, NetworkType.MAINNET), merchantCreationPlan())
    }

    @Test fun pendingMainnetWinsOverTestnetCurrent() {
        assertEquals(NetworkType.MAINNET, confirmNetwork(NetworkType.MAINNET, NetworkType.TESTNET))
    }

    @Test fun noPendingFollowsCurrentTestnet() {
        assertEquals(NetworkType.TESTNET, confirmNetwork(null, NetworkType.TESTNET))
    }

    @Test fun noPendingFollowsCurrentMainnet() {
        assertEquals(NetworkType.MAINNET, confirmNetwork(null, NetworkType.MAINNET))
    }
}
