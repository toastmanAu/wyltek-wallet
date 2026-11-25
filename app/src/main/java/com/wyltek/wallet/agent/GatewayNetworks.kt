package com.wyltek.wallet.agent

import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount

/**
 * The network a token's request is served on: the network of the account it is served on. That is the account
 * the token is bound to, except for a paired terminal following the Vault from mainnet to testnet (see
 * [com.wyltek.wallet.agent.server.effectiveAccount]). Null (no account) means the request is refused.
 */
fun gatewayNetworkFor(servedAccount: WalletAccount?): NetworkType? = servedAccount?.network

/**
 * Picks the per-network node (or repository) [R] for a token from the account it is served on. It never falls
 * back: a token without a known account gets null.
 */
class TokenNetworkRouter<R>(
    private val servedAccount: suspend (token: String) -> WalletAccount?,
    private val nodeFor: (NetworkType) -> R?,
) {
    suspend fun forToken(token: String): R? {
        val network = gatewayNetworkFor(servedAccount(token)) ?: return null
        return nodeFor(network)
    }
}
