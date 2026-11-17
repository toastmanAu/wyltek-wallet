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

    private val M = NetworkType.MAINNET
    private val T = NetworkType.TESTNET
    private val C = AccountType.CLASSIC

    @Test fun nothingPendingBelongsToEitherMode() {
        assertEquals(true, pendingBelongsToMode(false, null, null, true))
        assertEquals(true, pendingBelongsToMode(false, null, null, false))
    }

    @Test fun merchantPendingKeptInMerchantMode() {
        assertEquals(true, pendingBelongsToMode(true, M, C, true))
    }

    @Test fun merchantPendingDiscardedInNormalMode() {
        assertEquals(false, pendingBelongsToMode(true, M, C, false))
    }

    @Test fun normalPendingDiscardedInMerchantMode() {
        assertEquals(false, pendingBelongsToMode(true, null, AccountType.POST_QUANTUM, true))
        assertEquals(false, pendingBelongsToMode(true, null, AccountType.HYBRID, true))
        assertEquals(false, pendingBelongsToMode(true, null, C, true))
        assertEquals(false, pendingBelongsToMode(true, T, C, true))
    }

    @Test fun normalPendingKeptInNormalMode() {
        assertEquals(true, pendingBelongsToMode(true, null, C, false))
        assertEquals(true, pendingBelongsToMode(true, null, AccountType.HYBRID, false))
    }
}
