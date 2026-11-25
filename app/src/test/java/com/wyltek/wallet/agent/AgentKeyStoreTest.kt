package com.wyltek.wallet.agent

import com.wyltek.wallet.agent.service.gatewayAutoStart
import com.wyltek.wallet.agent.store.AgentBlobs
import com.wyltek.wallet.core.security.KeyWrapper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Disabling StrongBox must never lose the agent root secret (security review 2026-11-25). */
class AgentKeyStoreTest {
    private class Blobs(var commitWorks: Boolean = true, var commitLies: Boolean = false) : AgentBlobs {
        val m = HashMap<String, ByteArray>()
        override fun loadBlob(key: String) = m[key]
        override fun storeBlob(key: String, value: ByteArray) { m[key] = value }
        override fun storeBlobNow(key: String, value: ByteArray): Boolean {
            if (!commitWorks) return false
            if (!commitLies) m[key] = value
            return true
        }
        override fun deleteBlob(key: String) { m.remove(key) }
    }

    /** XOR "hardware" key; [alive] = false is the key deleted (or a hardware fault). */
    private class Wrapper(var alive: Boolean = true) : KeyWrapper {
        override fun isStrongBoxAvailable() = true
        override fun createStrongBoxKey() = true
        override fun wrapPrivateKey(privateKey: ByteArray): ByteArray? =
            if (alive) privateKey.map { (it.toInt() xor 0x5A).toByte() }.toByteArray() else null
        override fun unwrapPrivateKey(wrappedKey: ByteArray): ByteArray? = wrapPrivateKey(wrappedKey)
    }

    private val secret = "ab".repeat(32)

    private fun sealed(blobs: Blobs, w: Wrapper) {
        blobs.m["biscuit_root_pub_hex"] = "cd".repeat(32).toByteArray()
        blobs.m["biscuit_root_sec_sealed"] = w.wrapPrivateKey(secret.toByteArray())!!
        blobs.m["biscuit_root_sec_strongbox"] = byteArrayOf(1)
    }

    @Test fun `release moves the secret off the hardware key and it survives the key's deletion`() {
        val b = Blobs(); val w = Wrapper(); sealed(b, w)
        val ks = AgentKeyStore(b, w)
        assertEquals(secret, ks.rootSecretHex())
        assertTrue(ks.releaseStrongBox())
        w.alive = false                                   // deleteKey()
        assertEquals(secret, ks.rootSecretHex())
        assertNull(b.m["biscuit_root_sec_strongbox"])
        assertNull(b.m["biscuit_root_sec_sealed"])
        assertTrue(ks.releaseStrongBox())                 // again: nothing to do, still true
        assertEquals(secret, ks.rootSecretHex())
    }

    @Test fun `an unwrap that fails refuses the release and changes nothing`() {
        val b = Blobs(); val w = Wrapper(); sealed(b, w)
        val before = HashMap(b.m)
        w.alive = false
        assertFalse(AgentKeyStore(b, w).releaseStrongBox())
        assertEquals(before.keys, b.m.keys)
        w.alive = true
        assertEquals(secret, AgentKeyStore(b, w).rootSecretHex())
    }

    @Test fun `a write that does not reach the disk refuses the release and keeps the sealed copy`() {
        for (blobs in listOf(Blobs(commitWorks = false), Blobs(commitLies = true))) {
            val w = Wrapper(); sealed(blobs, w)
            val ks = AgentKeyStore(blobs, w)
            assertFalse(ks.releaseStrongBox())
            assertArrayEquals(byteArrayOf(1), blobs.m["biscuit_root_sec_strongbox"])
            assertEquals(secret, ks.rootSecretHex())
        }
    }

    @Test fun `a kill after the software copy was written still reads the secret, and release finishes the job`() {
        val b = Blobs(); val w = Wrapper(); sealed(b, w)
        b.m["biscuit_root_sec_soft"] = secret.toByteArray()   // written; sealed copy and flag not yet removed
        w.alive = false
        val ks = AgentKeyStore(b, w)
        assertEquals(secret, ks.rootSecretHex())
        assertTrue(ks.releaseStrongBox())
        assertNull(b.m["biscuit_root_sec_sealed"])
    }

    @Test fun `nothing sealed by the hardware key - release is true and provisions nothing`() {
        val empty = Blobs()
        assertTrue(AgentKeyStore(empty, Wrapper()).releaseStrongBox())
        assertTrue(empty.m.isEmpty())
        val soft = Blobs()
        soft.m["biscuit_root_pub_hex"] = "cd".repeat(32).toByteArray()
        soft.m["biscuit_root_sec_sealed"] = secret.toByteArray()       // stored without StrongBox
        val ks = AgentKeyStore(soft, Wrapper(alive = false))
        assertTrue(ks.releaseStrongBox())
        assertEquals(secret, ks.rootSecretHex())
    }

    @Test fun `the gateway starts by itself only when paired, not running and there is an address`() {
        assertTrue(gatewayAutoStart(paired = true, running = false, hasBindAddress = true))
        assertFalse(gatewayAutoStart(paired = true, running = false, hasBindAddress = false))   // mobile data only
        assertFalse(gatewayAutoStart(paired = false, running = false, hasBindAddress = true))
        assertFalse(gatewayAutoStart(paired = true, running = true, hasBindAddress = true))
    }
}
