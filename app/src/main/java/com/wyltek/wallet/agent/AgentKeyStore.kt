package com.wyltek.wallet.agent

import com.wyltek.wallet.agent.store.AgentBlobs
import com.wyltek.wallet.core.native.agentRootKeypair
import com.wyltek.wallet.core.security.KeyWrapper

/**
 * Provisions and stores the biscuit root Ed25519 keypair — independent of the wallet
 * seed (compromise of one is not compromise of the other). The secret is sealed with
 * StrongBox when available (hardware-backed AES-256-GCM via AndroidKeyStore), else
 * stored directly via the EncryptedSharedPreferences AES-GCM in AgentSecureStore.
 * The public half is always stored in the clear (it's public).
 *
 * Losing this secret means no pairing can ever be minted again, so the StrongBox key that seals it must never
 * be deleted while it is the only way to read it: [releaseStrongBox] moves the secret off it first.
 *
 * All operations are idempotent: the first call provisions, subsequent calls load.
 */
class AgentKeyStore(
    private val secure: AgentBlobs,
    private val strongBox: KeyWrapper
) {
    /** Returns the hex-encoded Ed25519 public key, provisioning on first use. */
    fun rootPublicHex(): String {
        provisionIfNeeded()
        return String(secure.loadBlob(KEY_PUB)!!, Charsets.UTF_8)
    }

    /**
     * Returns the hex-encoded Ed25519 secret key, provisioning on first use.
     * If StrongBox is available, the stored bytes are unwrapped first.
     */
    fun rootSecretHex(): String {
        provisionIfNeeded()
        // A secret moved off StrongBox (releaseStrongBox) wins over whatever sealed copy is still stored.
        secure.loadBlob(KEY_SEC_SOFT)?.let { return String(it, Charsets.UTF_8) }
        val stored = secure.loadBlob(KEY_SEC_SEALED)!!
        val raw = if (secure.loadBlob(KEY_SEC_STRONGBOX_USED) != null) {
            strongBox.unwrapPrivateKey(stored)
                ?: throw IllegalStateException("StrongBox unwrap failed — AndroidKeyStore key missing or hardware fault")
        } else {
            stored
        }
        return String(raw, Charsets.UTF_8)
    }

    private fun provisionIfNeeded() {
        if (secure.loadBlob(KEY_PUB) != null &&
            (secure.loadBlob(KEY_SEC_SEALED) != null || secure.loadBlob(KEY_SEC_SOFT) != null)) return

        val kp = agentRootKeypair()

        secure.storeBlob(KEY_PUB, kp.publicHex.toByteArray(Charsets.UTF_8))

        val secretBytes = kp.secretHex.toByteArray(Charsets.UTF_8)
        // createStrongBoxKey() is idempotent (an existing key is kept); the availability probe creates nothing.
        val sbAvailable = strongBox.isStrongBoxAvailable() && strongBox.createStrongBoxKey()
        if (sbAvailable) {
            val wrapped = strongBox.wrapPrivateKey(secretBytes)
            if (wrapped != null) {
                secure.storeBlob(KEY_SEC_SEALED, wrapped)
                secure.storeBlob(KEY_SEC_STRONGBOX_USED, byteArrayOf(1))
                return
            }
        }
        // StrongBox unavailable or wrap failed — store via EncryptedSharedPreferences
        secure.storeBlob(KEY_SEC_SEALED, secretBytes)
    }

    /**
     * Moves the root secret off the StrongBox key, into this store's own encryption. True = nothing of the
     * agent's is sealed by the StrongBox key (any longer), so that key may be deleted. False = the secret could
     * not be moved and NOTHING was changed: the key must be kept.
     *
     * Safe against a kill at any step: the software copy is written to its own slot, on disk and read back,
     * before the sealed copy is touched, and [rootSecretHex] prefers that slot. Never provisions.
     */
    fun releaseStrongBox(): Boolean {
        if (secure.loadBlob(KEY_SEC_SOFT) == null) {
            val sealed = secure.loadBlob(KEY_SEC_SEALED) ?: return true            // never provisioned
            if (secure.loadBlob(KEY_SEC_STRONGBOX_USED) == null) return true        // already software-only
            val raw = strongBox.unwrapPrivateKey(sealed) ?: return false
            if (!secure.storeBlobNow(KEY_SEC_SOFT, raw)) return false
            if (secure.loadBlob(KEY_SEC_SOFT)?.contentEquals(raw) != true) return false
        }
        secure.deleteBlob(KEY_SEC_STRONGBOX_USED)
        secure.deleteBlob(KEY_SEC_SEALED)
        return true
    }

    companion object {
        private const val KEY_PUB = "biscuit_root_pub_hex"
        private const val KEY_SEC_SEALED = "biscuit_root_sec_sealed"
        private const val KEY_SEC_STRONGBOX_USED = "biscuit_root_sec_strongbox"
        private const val KEY_SEC_SOFT = "biscuit_root_sec_soft"   // the secret after releaseStrongBox
    }
}
