package com.wyltek.wallet.core.security

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The part of [StrongBoxManager] a key store needs, so that its logic can be tested without a keystore. */
interface KeyWrapper {
    fun isStrongBoxAvailable(): Boolean
    fun createStrongBoxKey(): Boolean
    fun wrapPrivateKey(privateKey: ByteArray): ByteArray?
    fun unwrapPrivateKey(wrappedKey: ByteArray): ByteArray?
}

class StrongBoxManager(context: Context) : KeyWrapper {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = context.getSharedPreferences("strongbox_manager", Context.MODE_PRIVATE)
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private val KEY_ALIAS = "wyltek_wallet_strongbox_key"
    private val GCM_TAG_LENGTH = 128
    private val IV_LENGTH = 12

    /**
     * Whether this device has a StrongBox keystore. Side-effect free: it must NEVER generate a key under KEY_ALIAS.
     * It used to, and since getSecurityInfo() runs at every app start, each launch replaced the key and left every
     * blob wrapped by an earlier launch undecryptable (keystore2 VERIFICATION_FAILED; the agent root secret, so no
     * new pairing key could be minted after a restart). Bench 2026-11-20.
     */
    override fun isStrongBoxAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    fun isKeyCreated(): Boolean {
        return keyStore.containsAlias(KEY_ALIAS)
    }

    override fun createStrongBoxKey(): Boolean {
        return try {
            if (isKeyCreated()) return true

            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore"
            )
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setIsStrongBoxBacked(true)
                .build()

            keyGenerator.init(spec)
            keyGenerator.generateKey()

            prefs.edit().putBoolean("strongbox_enabled", true).apply()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun encryptData(plaintext: ByteArray): ByteArray? {
        return try {
            val key = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry ?: return null
            val secretKey = key.secretKey

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)

            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)

            iv + ciphertext
        } catch (e: Exception) {
            null
        }
    }

    fun decryptData(ciphertext: ByteArray): ByteArray? {
        return try {
            if (ciphertext.size < IV_LENGTH + GCM_TAG_LENGTH / 8) return null

            val iv = ciphertext.copyOfRange(0, IV_LENGTH)
            val encryptedData = ciphertext.copyOfRange(IV_LENGTH, ciphertext.size)

            val key = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry ?: return null
            val secretKey = key.secretKey

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)

            cipher.doFinal(encryptedData)
        } catch (e: Exception) {
            null
        }
    }

    override fun wrapPrivateKey(privateKey: ByteArray): ByteArray? {
        return encryptData(privateKey)
    }

    override fun unwrapPrivateKey(wrappedKey: ByteArray): ByteArray? {
        return decryptData(wrappedKey)
    }

    /**
     * Deletes the hardware key. Everything it wrapped becomes undecryptable for good, so the caller must first
     * move every such blob elsewhere (AgentKeyStore.releaseStrongBox for the agent root secret).
     */
    fun deleteKey(): Boolean {
        return try {
            keyStore.deleteEntry(KEY_ALIAS)
            prefs.edit().putBoolean("strongbox_enabled", false).apply()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun isStrongBoxEnabled(): Boolean {
        return prefs.getBoolean("strongbox_enabled", false) && isKeyCreated()
    }

    fun getSecurityInfo(): SecurityInfo {
        return SecurityInfo(
            strongBoxAvailable = isStrongBoxAvailable(),
            strongBoxEnabled = isStrongBoxEnabled(),
            keyCreated = isKeyCreated(),
            algorithm = "AES-256-GCM",
            keyStore = "AndroidKeyStore"
        )
    }
}

data class SecurityInfo(
    val strongBoxAvailable: Boolean,
    val strongBoxEnabled: Boolean,
    val keyCreated: Boolean,
    val algorithm: String,
    val keyStore: String
)
