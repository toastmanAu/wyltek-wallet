package com.wyltek.wallet.onboarding

import com.wyltek.wallet.agent.PrepaidGatewayMapping
import com.wyltek.wallet.core.model.AccountType
import com.wyltek.wallet.core.model.AddressFormatVersion
import com.wyltek.wallet.core.model.CkbAddress
import com.wyltek.wallet.core.model.LockScript
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount
import com.wyltek.wallet.core.native.CapInfo
import com.wyltek.wallet.core.native.Scope
import com.wyltek.wallet.core.native.TokenSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MerchantRulesTest {
    private val secp = PrepaidGatewayMapping.SECP256K1_BLAKE160_CODE_HASH
    private val otherLock = "0x" + "ab".repeat(32)

    private fun account(
        type: AccountType = AccountType.CLASSIC,
        network: NetworkType = NetworkType.MAINNET,
        codeHashes: List<String> = listOf(secp)
    ) = WalletAccount(
        id = "acct-1",
        name = "Shop",
        type = type,
        network = network,
        addresses = codeHashes.map {
            CkbAddress(
                bech32m = "ckb1qexample",
                lockScript = LockScript(codeHash = it, hashType = "type", args = "0x" + "11".repeat(20)),
                network = network,
                formatVersion = AddressFormatVersion.CKB2021
            )
        },
        createdAt = 0L
    )

    @Test fun mainnetClassicSecpIsEligible() = assertTrue(merchantEligible(account()))

    @Test fun codeHashCaseDoesNotMatter() =
        assertTrue(merchantEligible(account(codeHashes = listOf(secp.uppercase().replace("0X", "0x")))))

    @Test fun testnetIsNotEligible() = assertFalse(merchantEligible(account(network = NetworkType.TESTNET)))

    @Test fun devnetIsNotEligible() = assertFalse(merchantEligible(account(network = NetworkType.DEVNET)))

    @Test fun postQuantumIsNotEligible() = assertFalse(merchantEligible(account(type = AccountType.POST_QUANTUM)))

    @Test fun hybridIsNotEligible() = assertFalse(merchantEligible(account(type = AccountType.HYBRID)))

    @Test fun noAddressIsNotEligible() = assertFalse(merchantEligible(account(codeHashes = emptyList())))

    @Test fun firstAddressNotSecpIsNotEligible() =
        assertFalse(merchantEligible(account(codeHashes = listOf(otherLock, secp))))

    @Test fun wizardSpecIsExactlyTheFixedKey() {
        val spec = wizardTokenSpec("ckb1qshop")
        assertEquals(
            TokenSpec(
                account = "ckb1qshop",
                scopes = listOf(Scope.SEND_CKB),
                caps = listOf(CapInfo(asset = "CKB", cumulative = 0L, windowSeconds = 0L, windowLimit = 0L, autoLimit = 1L)),
                ttlUnix = null,
                allowTo = emptyList(),
                allowIp = emptyList()
            ),
            spec
        )
    }

    @Test fun wizardSpecFieldByField() {
        val spec = wizardTokenSpec("ckb1qshop")
        assertEquals("ckb1qshop", spec.account)
        assertEquals(listOf(Scope.SEND_CKB), spec.scopes)
        assertEquals(1, spec.caps.size)
        val cap = spec.caps.single()
        assertEquals("CKB", cap.asset)
        assertEquals(0L, cap.cumulative)
        assertEquals(0L, cap.windowSeconds)
        assertEquals(0L, cap.windowLimit)
        // 1 shannon, NOT 0: under policy.rs an auto limit of 0 means every send is automatic.
        assertEquals(1L, cap.autoLimit)
        assertNull(spec.ttlUnix)
        assertTrue(spec.allowTo.isEmpty())
        assertTrue(spec.allowIp.isEmpty())
    }

    @Test fun wizardSpecIsFreshEachCall() {
        // The binding's data classes are mutable (var); callers must not share one instance.
        val a = wizardTokenSpec("ckb1qshop")
        a.caps[0].autoLimit = 0L
        assertEquals(1L, wizardTokenSpec("ckb1qshop").caps.single().autoLimit)
    }
}
