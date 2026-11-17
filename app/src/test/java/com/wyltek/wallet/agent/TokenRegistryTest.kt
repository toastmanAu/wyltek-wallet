package com.wyltek.wallet.agent

import com.wyltek.wallet.agent.db.TokenRegistryEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The registry half of [AgentTokenService.mint]. The mint itself is native (rust-core) and the registry is Room, neither of
 * which runs in a JVM unit test, so the duplicate handling is a separate function fed fakes of the two DAO calls.
 */
class TokenRegistryTest {
    private val rows = mutableMapOf<String, TokenRegistryEntity>()
    private val exists: suspend (String) -> Boolean = { it in rows }
    /** Mirrors Room's default @Insert (OnConflictStrategy.ABORT) on the tokenId primary key. */
    private val insert: suspend (TokenRegistryEntity) -> Unit = {
        if (it.tokenId in rows) throw IllegalStateException("UNIQUE constraint failed: token_registry.tokenId")
        rows[it.tokenId] = it
    }

    private fun entity(id: String) = TokenRegistryEntity(tokenId = id, token = "secret-biscuit-$id", account = "ckb1qshop", createdAt = 1L)

    @Test fun aNewIdIsRegistered() = runTest {
        registerToken(entity("a"), exists, insert)
        assertTrue("a" in rows)
    }

    @Test fun twoDifferentIdsBothRegister() = runTest {
        registerToken(entity("a"), exists, insert)
        registerToken(entity("b"), exists, insert)
        assertEquals(setOf("a", "b"), rows.keys)
    }

    @Test fun aDuplicateIdIsAClearErrorAndLeavesTheFirstRow() = runTest {
        registerToken(entity("a"), exists, insert)
        val first = rows.getValue("a")
        try {
            registerToken(entity("a").copy(createdAt = 2L), exists, insert)
            fail("a duplicate id must not register")
        } catch (e: DuplicateTokenException) {
            assertEquals("a", e.tokenId)
            assertTrue(e.message!!.contains("already"))
            assertFalse(e.message!!.contains("secret-biscuit"))
        }
        assertEquals(first, rows.getValue("a"))
    }

    @Test fun aDuplicateThatSlipsPastTheCheckStillReadsAsDuplicate() = runTest {
        // Two mints racing: the existence check says no for both, the second insert hits the constraint.
        var checks = 0
        val racyExists: suspend (String) -> Boolean = { checks++; if (checks == 1) false else it in rows }
        rows["a"] = entity("a")
        try {
            registerToken(entity("a"), racyExists, insert)
            fail("a duplicate id must not register")
        } catch (e: DuplicateTokenException) {
            assertEquals("a", e.tokenId)
        }
    }

    @Test fun anInsertFailureThatIsNotADuplicateIsRethrownAsIs() = runTest {
        val broken: suspend (TokenRegistryEntity) -> Unit = { throw IllegalStateException("disk I/O error") }
        try {
            registerToken(entity("a"), exists, broken)
            fail("expected the insert failure")
        } catch (e: DuplicateTokenException) {
            fail("not a duplicate")
        } catch (e: IllegalStateException) {
            assertEquals("disk I/O error", e.message)
        }
    }
}
