package com.wyltek.wallet.agent

import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount

/**
 * The network a token's request is served on: the network of the account the token is bound to.
 * Never the app-wide network. Null (no account) means the request is refused.
 */
fun gatewayNetworkFor(boundAccount: WalletAccount?): NetworkType? = boundAccount?.network

/**
 * Picks the per-network node (or repository) [R] for a token. It has no view of the app-wide network by
 * construction, and it never falls back: a token without a known bound account gets null.
 */
class TokenNetworkRouter<R>(
    private val boundAccount: suspend (token: String) -> WalletAccount?,
    private val nodeFor: (NetworkType) -> R?,
) {
    suspend fun forToken(token: String): R? {
        val network = gatewayNetworkFor(boundAccount(token)) ?: return null
        return nodeFor(network)
    }
}
