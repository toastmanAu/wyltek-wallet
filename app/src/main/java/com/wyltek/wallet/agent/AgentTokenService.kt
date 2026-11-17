package com.wyltek.wallet.agent

import com.wyltek.wallet.agent.db.AgentDatabase
import com.wyltek.wallet.agent.db.TokenRegistryEntity
import com.wyltek.wallet.core.native.CapInfo
import com.wyltek.wallet.core.native.TokenSpec
import com.wyltek.wallet.core.native.mintToken
import com.wyltek.wallet.core.native.tokenCaps
import com.wyltek.wallet.core.native.tokenIdOf

data class MintedToken(val token: String, val tokenId: String) {
    /** The token is a bearer credential: never let the default data-class toString print it. */
    override fun toString(): String = "MintedToken(token=<redacted>, tokenId=$tokenId)"
}

/**
 * A token with this id is already in the registry. The id is a hash of the token's spec, so this means a key with
 * exactly the same settings was minted before. The message names the id only, never the token.
 */
class DuplicateTokenException(val tokenId: String, cause: Throwable? = null) : IllegalStateException(
    "A key with exactly these settings is already registered (id ${tokenId.take(8)}). Change a setting, such as the expiry, and mint again.",
    cause
)

/**
 * Records [entity], refusing a tokenId that is already registered with [DuplicateTokenException] rather than the
 * database's constraint error. An insert that fails for another reason is rethrown unchanged.
 */
internal suspend fun registerToken(
    entity: TokenRegistryEntity,
    exists: suspend (String) -> Boolean,
    insert: suspend (TokenRegistryEntity) -> Unit,
) {
    if (exists(entity.tokenId)) throw DuplicateTokenException(entity.tokenId)
    try {
        insert(entity)
    } catch (e: Exception) {
        // Another mint of the same spec may have won the race between the check and the insert.
        if (exists(entity.tokenId)) throw DuplicateTokenException(entity.tokenId, e)
        throw e
    }
}

/** Mints biscuit tokens via the Rust core and records them in the encrypted registry. */
class AgentTokenService(
    private val keyStore: AgentKeyStore,
    db: AgentDatabase
) {
    private val dao = db.agentDao()

    suspend fun mint(spec: TokenSpec): MintedToken {
        val secret = keyStore.rootSecretHex()
        val pub = keyStore.rootPublicHex()
        val token = mintToken(spec, secret)
        val tokenId = tokenIdOf(token, pub)
        registerToken(
            TokenRegistryEntity(
                tokenId = tokenId,
                token = token,
                account = spec.account,
                revoked = false,
                createdAt = epochSeconds()
            ),
            exists = { dao.tokenIdCount(it) > 0 },
            insert = { dao.insertToken(it) },
        )
        return MintedToken(token, tokenId)
    }

    suspend fun list(): List<TokenRegistryEntity> = dao.allTokens()

    suspend fun revoke(tokenId: String) = dao.revoke(tokenId)

    suspend fun isRevoked(tokenId: String): Boolean = dao.isRevoked(tokenId) ?: false

    fun caps(token: String): List<CapInfo> = tokenCaps(token, keyStore.rootPublicHex())

    private fun epochSeconds(): Long = System.currentTimeMillis() / 1000
}
