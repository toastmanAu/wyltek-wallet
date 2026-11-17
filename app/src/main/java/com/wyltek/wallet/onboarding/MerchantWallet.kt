package com.wyltek.wallet.onboarding

import com.wyltek.wallet.core.model.AccountType
import com.wyltek.wallet.core.model.NetworkType

/** What kind of account, on which network, a wallet creation produces. */
data class WalletCreationPlan(val type: AccountType, val network: NetworkType)

/** The shop wallet is always a classic account on the CKB main network. */
fun merchantCreationPlan(): WalletCreationPlan =
    WalletCreationPlan(AccountType.CLASSIC, NetworkType.MAINNET)

/** A network fixed at creation time wins over whatever the app network is at confirm time. */
fun confirmNetwork(pendingNetwork: NetworkType?, currentNetwork: NetworkType): NetworkType =
    pendingNetwork ?: currentNetwork

/**
 * A pending creation belongs to the mode that started it. True when nothing is pending;
 * merchant mode keeps only the merchant plan, normal mode keeps only a creation with no fixed network.
 */
fun pendingBelongsToMode(
    hasPendingMnemonic: Boolean,
    pendingNetwork: NetworkType?,
    pendingType: AccountType?,
    merchantMode: Boolean
): Boolean {
    if (!hasPendingMnemonic) return true
    return if (merchantMode) {
        val plan = merchantCreationPlan()
        pendingNetwork == plan.network && pendingType == plan.type
    } else {
        pendingNetwork == null
    }
}
