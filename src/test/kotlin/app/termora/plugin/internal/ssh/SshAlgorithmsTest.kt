package app.termora.plugin.internal.ssh

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
import app.termora.Options
import app.termora.ssh.SshExtensions
import app.termora.ssh.sk.SshSkKeys
import app.termora.ssh.sk.SshSkSignatures
import org.apache.sshd.client.ClientBuilder
import org.apache.sshd.common.kex.BuiltinDHFactories
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.util.security.SecurityUtils
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshAlgorithmsTest {

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 验证密钥交换默认策略以 MINA 默认列表作为正常优先级，并将兼容警告算法保留在警告区且不遗漏可用算法。
     */
    @Test
    @DisplayName("算法策略-默认策略以 MINA 优先级为准并保留警告区")
    fun testDefaultPolicyUsesMinaPriorityAndCompatibilityWarnings() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        val policy = catalog.defaultPolicy()

        assertEquals(catalog.minaDefaults, policy.normal)
        assertEquals(catalog.compatibilityWarnings, policy.warn)
        assertEquals(catalog.available.toSet(), (policy.normal + policy.warn + policy.disabled).toSet())
    }

    /**
     * 验证策略规范化会保留已保存列表中的失效算法，并将当前运行时新增的算法默认放入禁用区。
     */
    @Test
    @DisplayName("算法策略-规范化保留历史未知算法并将新增算法放入禁用区")
    fun testPolicyNormalizationPreservesMissingAndDisablesNewAlgorithms() {
        val policy = SshAlgorithmPolicy(
            normal = listOf("removed-algorithm"),
            warn = listOf("warning-algorithm"),
        )

        val normalized = policy.normalized(listOf("new-algorithm"))

        assertEquals(listOf("removed-algorithm"), normalized.normal)
        assertEquals(listOf("warning-algorithm"), normalized.warn)
        assertEquals(listOf("new-algorithm"), normalized.disabled)
    }

    /**
     * 验证移除旧版迁移后，仅含旧逗号分隔键而无 `sshAlgorithmsCustomized=true` 标记的配置仍判定为未自定义，
     * 返回实时默认策略并保留兼容警告区。
     */
    @Test
    @DisplayName("算法策略-忽略旧版逗号配置并保持未自定义默认策略")
    fun testLegacyCommaOrderIgnoredAndFallsBackToDefaults() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
        val reordered = catalog.minaDefaults.reversed()
        val extras = mapOf("sshCipherAlgorithms" to reordered.joinToString(","))

        assertFalse(SshAlgorithms.isCustomized(extras))
        val policy = SshAlgorithms.policy(SshAlgorithmCategory.Cipher, extras)
        assertEquals(catalog.defaultPolicy(), policy)

        val hostKeyCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.HostKey)
        val legacyHostKeyDefaults = hostKeyCatalog.defaultPolicy().enabled().filter { it != "ssh-mldsa44-ed25519" }
        val legacyHostExtras = mapOf("sshHostKeyAlgorithms" to legacyHostKeyDefaults.joinToString(","))
        assertFalse(SshAlgorithms.isCustomized(legacyHostExtras))
        assertEquals(hostKeyCatalog.defaultPolicy(), SshAlgorithms.policy(SshAlgorithmCategory.HostKey, legacyHostExtras))
    }

    /**
     * 验证开启算法自定义后，`SshClients.openClient` 只装配正常区和警告区中的已启用算法，并严格保持配置顺序。
     */
    @Test
    @DisplayName("算法策略-客户端仅装配已启用算法并保持配置顺序")
    fun testClientAppliesEnabledAlgorithmsInConfiguredOrder() {
        val category = SshAlgorithmCategory.Cipher
        val catalog = SshAlgorithms.catalog(category)
        val first = catalog.available.last()
        val second = catalog.available.first()
        val policy = SshAlgorithmPolicy(
            normal = listOf(first),
            warn = listOf(second),
            disabled = catalog.available.filter { it != first && it != second },
        )
        val host = host(
            mapOf(
                SshAlgorithms.CUSTOMIZED_KEY to "true",
                category.policyKey to SshAlgorithms.encodePolicy(policy),
            ) + defaultPoliciesExcept(category)
        )

        val client = SshClients.openClient(host)
        try {
            assertEquals(listOf(first, second), client.cipherFactories.map { it.name })
        } finally {
            client.close()
        }
    }

    /**
     * 验证关闭算法自定义时，客户端回退使用 Apache MINA SSHD 的默认加密算法工厂列表。
     */
    @Test
    @DisplayName("算法策略-关闭自定义时客户端回退至 MINA 默认加密算法")
    fun testDisabledCustomizationUsesMinaDefaultCiphers() {
        val client = SshClients.openClient(host(mapOf(SshAlgorithms.CUSTOMIZED_KEY to "false")))
        try {
            assertEquals(
                ClientBuilder.setUpDefaultCiphers(true).map { it.name },
                client.cipherFactories.map { it.name },
            )
        } finally {
            client.close()
        }
    }

    /**
     * 验证双向协商结果同时命中警告区同一加密算法时，`negotiatedWarnings` 去重后只报告一条警告。
     */
    @Test
    @DisplayName("算法策略-双向协商同一警告算法仅产生单条告警")
    fun testNegotiatedWarningDeduplicatedAcrossDirections() {
        val category = SshAlgorithmCategory.Cipher
        val warned = SshAlgorithms.catalog(category).available.first()
        val extras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "true",
            category.policyKey to SshAlgorithms.encodePolicy(SshAlgorithmPolicy(warn = listOf(warned))),
        )
        val warnings = SshAlgorithms.negotiatedWarnings(
            extras,
            mapOf(
                KexProposalOption.C2SENC to warned,
                KexProposalOption.S2CENC to warned,
            ),
        )

        assertEquals(listOf(SshAlgorithmWarning(category, warned)), warnings)
    }

    /**
     * 验证 BouncyCastle 已注册且后量子密钥交换算法（ML-KEM 与 NTRU Prime）均已纳入默认目录。
     */
    @Test
    @DisplayName("算法策略-注册 BouncyCastle 并启用后量子密钥交换算法")
    fun testBouncyCastleAndPostQuantumKexAlgorithmsAvailable() {
        assertTrue(SecurityUtils.isBouncyCastleRegistered())

        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        assertTrue("mlkem768x25519-sha256" in catalog.available)
        assertTrue("sntrup761x25519-sha512@openssh.com" in catalog.available)
        assertTrue("mlkem768x25519-sha256" in catalog.minaDefaults)
        assertTrue("sntrup761x25519-sha512@openssh.com" in catalog.minaDefaults)
    }

    /**
     * 验证未启用自定义时，即便 `extras` 中残留旧版默认快照也会被忽略并直接展示实时默认策略。
     */
    @Test
    @DisplayName("算法策略-未自定义时忽略陈旧快照并采用实时默认策略")
    fun testUncustomizedStaleSnapshotUsesLiveDefaults() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        val defaultPolicy = catalog.defaultPolicy()
        val preBcNormal = defaultPolicy.normal.filterNot { it.startsWith("mlkem") || it.startsWith("sntrup761") }
        val extras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "false",
            SshAlgorithmCategory.KeyExchange.policyKey to SshAlgorithms.encodePolicy(
                SshAlgorithmPolicy(normal = preBcNormal, warn = defaultPolicy.warn)
            ),
        )

        assertFalse(SshAlgorithms.isCustomized(extras))
        val resolved = SshAlgorithms.policy(SshAlgorithmCategory.KeyExchange, extras)
        assertEquals(defaultPolicy, resolved)
        assertTrue("mlkem768x25519-sha256" in resolved.normal)
        assertTrue(SshAlgorithms.savedCustomPolicies(extras).isEmpty())
    }

    /**
     * 验证临时关闭自定义开关时，解析时使用默认策略，但用户真正修改过的重排/提权覆盖项仍保存在 `savedCustomPolicies`。
     */
    @Test
    @DisplayName("算法策略-关闭自定义开关时保留用户显式修改的算法覆盖")
    fun testDisabledCustomizationPreservesGenuineUserOverrides() {
        val cipherCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
        val reorderedCipher = cipherCatalog.defaultPolicy().copy(normal = cipherCatalog.minaDefaults.reversed())
        val kexCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        val kexDefaults = kexCatalog.defaultPolicy()
        val promotedWarning = kexDefaults.warn.first()
        val promotedKex = SshAlgorithmPolicy(
            normal = kexDefaults.normal + promotedWarning,
            warn = kexDefaults.warn.drop(1),
            disabled = kexDefaults.disabled,
        )
        val extras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "false",
            SshAlgorithmCategory.Cipher.policyKey to SshAlgorithms.encodePolicy(reorderedCipher),
            SshAlgorithmCategory.KeyExchange.policyKey to SshAlgorithms.encodePolicy(promotedKex),
            SshAlgorithmCategory.Mac.policyKey to SshAlgorithms.encodePolicy(
                SshAlgorithms.catalog(SshAlgorithmCategory.Mac).defaultPolicy()
            ),
        )

        assertEquals(cipherCatalog.defaultPolicy(), SshAlgorithms.policy(SshAlgorithmCategory.Cipher, extras))
        assertEquals(kexDefaults, SshAlgorithms.policy(SshAlgorithmCategory.KeyExchange, extras))

        val saved = SshAlgorithms.savedCustomPolicies(extras)
        assertEquals(setOf(SshAlgorithmCategory.Cipher, SshAlgorithmCategory.KeyExchange), saved.keys)
        assertEquals(reorderedCipher.normalized(cipherCatalog.available), saved[SshAlgorithmCategory.Cipher])
        assertEquals(promotedKex.normalized(kexCatalog.available), saved[SshAlgorithmCategory.KeyExchange])
    }

    /**
     * 验证已自定义旧版密钥交换策略的主机在升级规范化后，新引入的后量子算法保持在 `disabled` 中不静默开启。
     */
    @Test
    @DisplayName("算法策略-已自定义旧 KEX 策略升级后保持后量子算法禁用")
    fun testCustomizedLegacyKexPolicyKeepsPostQuantumDisabled() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        val defaultPolicy = catalog.defaultPolicy()
        val preBcNormal = defaultPolicy.normal.filterNot { it.startsWith("mlkem") || it.startsWith("sntrup761") }
        val extras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "true",
            SshAlgorithmCategory.KeyExchange.policyKey to SshAlgorithms.encodePolicy(
                SshAlgorithmPolicy(normal = preBcNormal, warn = defaultPolicy.warn)
            ),
        )

        val resolved = SshAlgorithms.policy(SshAlgorithmCategory.KeyExchange, extras)
        assertTrue("mlkem768x25519-sha256" in resolved.disabled)
        assertTrue("sntrup761x25519-sha512@openssh.com" in resolved.disabled)
        assertFalse("mlkem768x25519-sha256" in resolved.enabled())
    }

    /**
     * 验证 `filterCustomPolicies` 会保留被显式禁用了默认算法的分类，并过滤掉未改动的默认策略。
     */
    @Test
    @DisplayName("算法策略-过滤自定义策略时保留被禁用的默认项并剔除未改动项")
    fun testFilterCustomPoliciesRetainsDisabledDefaultsAndDropsUntouched() {
        val kexCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        val defaultPolicy = kexCatalog.defaultPolicy()
        val withDisabledDefault = defaultPolicy.copy(
            normal = defaultPolicy.normal.drop(1),
            disabled = listOf(defaultPolicy.normal.first()) + defaultPolicy.disabled,
        )
        val filtered = SshAlgorithms.filterCustomPolicies(
            mapOf(
                SshAlgorithmCategory.KeyExchange to withDisabledDefault,
                SshAlgorithmCategory.Cipher to SshAlgorithms.catalog(SshAlgorithmCategory.Cipher).defaultPolicy(),
            )
        )

        assertEquals(setOf(SshAlgorithmCategory.KeyExchange), filtered.keys)
    }

    /**
     * 验证三层继承规则：未自定义的主机继承全局算法、警告和 DH group1 开关，主机自定义后按分类覆盖全局配置，切回默认策略时亦能保留与全局的差异。
     */
    @Test
    @DisplayName("算法策略-三层继承优先应用全局配置并允许主机按分类覆盖")
    fun testThreeLayerInheritanceGlobalAndHostOverride() {
        val cipherCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
        val firstCipher = cipherCatalog.available.last()
        val globalCipherPolicy = SshAlgorithmPolicy(
            normal = listOf(firstCipher),
            warn = listOf(cipherCatalog.available.first()),
            disabled = cipherCatalog.available.filter { it != firstCipher && it != cipherCatalog.available.first() },
        )
        val kexCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        val dhGroup1 = BuiltinDHFactories.Constants.DIFFIE_HELLMAN_GROUP1_SHA1
        val globalKexPolicy = SshAlgorithmPolicy(
            normal = kexCatalog.minaDefaults,
            warn = listOf(dhGroup1),
            disabled = kexCatalog.available.filter { it !in kexCatalog.minaDefaults && it != dhGroup1 },
        )
        val globalExtras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "true",
            SshAlgorithmCategory.Cipher.policyKey to SshAlgorithms.encodePolicy(globalCipherPolicy),
            SshAlgorithmCategory.KeyExchange.policyKey to SshAlgorithms.encodePolicy(globalKexPolicy),
        )

        val uncustomizedHost = host(mapOf(SshAlgorithms.CUSTOMIZED_KEY to "false"))
        val globalClient = SshClients.openClient(uncustomizedHost, globalExtras = globalExtras)
        try {
            assertEquals(listOf(firstCipher, cipherCatalog.available.first()), globalClient.cipherFactories.map { it.name })
            assertEquals(
                listOf(SshAlgorithmWarning(SshAlgorithmCategory.Cipher, cipherCatalog.available.first())),
                SshAlgorithms.negotiatedWarnings(
                    uncustomizedHost.options.extras,
                    mapOf(
                        KexProposalOption.C2SENC to cipherCatalog.available.first(),
                        KexProposalOption.S2CENC to cipherCatalog.available.first(),
                    ),
                    globalExtras,
                ),
            )
            assertTrue(SshAlgorithms.allowsDhGroup1(uncustomizedHost.options.extras, globalExtras))
        } finally {
            globalClient.close()
        }

        val hostOverrideCipher = SshAlgorithmPolicy(
            normal = listOf(cipherCatalog.available.first()),
            disabled = cipherCatalog.available.drop(1),
        )
        val customizedHost = host(
            mapOf(
                SshAlgorithms.CUSTOMIZED_KEY to "true",
                SshAlgorithmCategory.Cipher.policyKey to SshAlgorithms.encodePolicy(hostOverrideCipher),
            )
        )
        val hostClient = SshClients.openClient(customizedHost, globalExtras = globalExtras)
        try {
            assertEquals(listOf(cipherCatalog.available.first()), hostClient.cipherFactories.map { it.name })
            assertTrue(dhGroup1 in hostClient.keyExchangeFactories.map { it.name })
        } finally {
            hostClient.close()
        }

        val retainedResetToMina = SshAlgorithms.filterCustomPolicies(
            mapOf(
                SshAlgorithmCategory.Cipher to cipherCatalog.defaultPolicy(),
                SshAlgorithmCategory.KeyExchange to SshAlgorithms.basePolicy(SshAlgorithmCategory.KeyExchange, globalExtras),
            ),
            globalExtras,
        )
        assertEquals(setOf(SshAlgorithmCategory.Cipher), retainedResetToMina.keys)
    }

    /**
     * 验证 `ssh-mldsa44-ed25519` 已纳入主机密钥默认目录、不触发兼容告警，且优先级排在所有证书之后、`ssh-ed25519` 之前。
     */
    @Test
    @DisplayName("算法策略-ssh-mldsa44-ed25519 默认启用且位于证书之后与普通密钥首位")
    fun testMlDsa44Ed25519DefaultHostKeyCatalogPriority() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.HostKey)
        assertTrue("ssh-mldsa44-ed25519" in catalog.available)
        assertTrue("ssh-mldsa44-ed25519" in catalog.minaDefaults)
        assertFalse("ssh-mldsa44-ed25519" in catalog.compatibilityWarnings)

        val mldsaIndex = catalog.minaDefaults.indexOf("ssh-mldsa44-ed25519")
        val lastCertIndex = catalog.minaDefaults.indexOfLast { it.endsWith("-cert-v01@openssh.com") }
        val ed25519Index = catalog.minaDefaults.indexOf("ssh-ed25519")
        assertTrue(mldsaIndex > lastCertIndex)
        assertTrue(mldsaIndex < ed25519Index)
    }

    /**
     * 验证未开启算法自定义时，`SshClients.openClient` 会默认将 `ssh-mldsa44-ed25519` 注入客户端 `signatureFactories`。
     */
    @Test
    @DisplayName("算法策略-未自定义算法时客户端默认注入 ssh-mldsa44-ed25519")
    fun testUncustomizedClientIncludesMlDsa44Ed25519() {
        val client = SshClients.openClient(host(mapOf(SshAlgorithms.CUSTOMIZED_KEY to "false")))
        try {
            assertTrue("ssh-mldsa44-ed25519" in client.signatureFactories.map { it.name })
        } finally {
            client.close()
        }
    }

    /**
     * 验证已自定义过旧版主机密钥策略的主机在 `SshAlgorithms.policy` 规范化后，会把新加入的 `ssh-mldsa44-ed25519` 放入 `disabled` 而不会静默启用。
     */
    @Test
    @DisplayName("算法策略-已自定义旧主机密钥策略升级后保持新增 ssh-mldsa44-ed25519 禁用")
    fun testCustomizedLegacyHostKeyPolicyKeepsMlDsa44Ed25519Disabled() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.HostKey)
        val defaultPolicy = catalog.defaultPolicy()
        val legacyNormal = defaultPolicy.normal.filterNot { it == "ssh-mldsa44-ed25519" }
        val extras = mapOf(
            SshAlgorithms.CUSTOMIZED_KEY to "true",
            SshAlgorithmCategory.HostKey.policyKey to SshAlgorithms.encodePolicy(
                SshAlgorithmPolicy(normal = legacyNormal, warn = defaultPolicy.warn)
            ),
        )

        val resolved = SshAlgorithms.policy(SshAlgorithmCategory.HostKey, extras)
        assertTrue("ssh-mldsa44-ed25519" in resolved.disabled)
        assertFalse("ssh-mldsa44-ed25519" in resolved.enabled())
    }

    /**
     * 验证 `pubKeyAuthFactories` 允许现代签名算法（含 `ssh-mldsa44-ed25519` 及证书/`sk-*` 变体）优先于 `ssh-rsa` 系列，
     * 并严格排除 `ssh-dss` 与 `ssh-dss-cert-v01@openssh.com`。
     */
    @Test
    @DisplayName("算法策略-客户端公钥认证工厂按现代算法优先且排除 ssh-dss")
    fun testPubKeyAuthFactoriesOrderAndExcludeDss() {
        val factoryNames = SshAlgorithms.pubKeyAuthFactories().map { it.name }
        val expectedModern = listOf(
            "ssh-mldsa44-ed25519",
            "ssh-ed25519",
            "ssh-ed25519-cert-v01@openssh.com",
            "sk-ssh-ed25519@openssh.com",
            "ecdsa-sha2-nistp256",
            "ecdsa-sha2-nistp256-cert-v01@openssh.com",
            "ecdsa-sha2-nistp384",
            "ecdsa-sha2-nistp384-cert-v01@openssh.com",
            "ecdsa-sha2-nistp521",
            "ecdsa-sha2-nistp521-cert-v01@openssh.com",
            "sk-ecdsa-sha2-nistp256@openssh.com",
            "rsa-sha2-512",
            "rsa-sha2-512-cert-v01@openssh.com",
            "rsa-sha2-256",
            "rsa-sha2-256-cert-v01@openssh.com",
        )
        for (algorithm in expectedModern) {
            assertTrue(algorithm in factoryNames, "Expected $algorithm in $factoryNames")
        }
        assertTrue(factoryNames.indexOf("ssh-mldsa44-ed25519") < factoryNames.indexOf("ssh-ed25519"))
        assertTrue(factoryNames.indexOf("rsa-sha2-512") < factoryNames.indexOf("rsa-sha2-256"))
        assertTrue(factoryNames.indexOf("rsa-sha2-256") < factoryNames.indexOf("ssh-rsa"))
        assertTrue("ssh-rsa" in factoryNames)
        assertTrue("ssh-rsa-cert-v01@openssh.com" in factoryNames)
        assertFalse("ssh-dss" in factoryNames)
        assertFalse("ssh-dss-cert-v01@openssh.com" in factoryNames)
        assertEquals(
            SshAlgorithmCategory.entries.mapTo(mutableSetOf()) { it.policyKey } + SshAlgorithms.CUSTOMIZED_KEY,
            SshAlgorithms.managedExtraKeys(),
        )
    }

    /**
     * 验证 `isPubKeyAuthWarningAlgorithm` 仅命中 `ssh-rsa` 与 `ssh-rsa-cert-v01@openssh.com`。
     */
    @Test
    @DisplayName("算法策略-公钥认证警告算法判定仅命中 ssh-rsa 系列")
    fun testIsPubKeyAuthWarningAlgorithm() {
        assertTrue(SshAlgorithms.isPubKeyAuthWarningAlgorithm("ssh-rsa"))
        assertTrue(SshAlgorithms.isPubKeyAuthWarningAlgorithm("ssh-rsa-cert-v01@openssh.com"))
        assertTrue(SshAlgorithms.isPubKeyAuthWarningAlgorithm("SSH-RSA"))

        assertFalse(SshAlgorithms.isPubKeyAuthWarningAlgorithm("ssh-mldsa44-ed25519"))
        assertFalse(SshAlgorithms.isPubKeyAuthWarningAlgorithm("rsa-sha2-512"))
        assertFalse(SshAlgorithms.isPubKeyAuthWarningAlgorithm("rsa-sha2-256"))
        assertFalse(SshAlgorithms.isPubKeyAuthWarningAlgorithm("ssh-ed25519"))
        assertFalse(SshAlgorithms.isPubKeyAuthWarningAlgorithm("ssh-dss"))
    }

    /**
     * 验证 `pubKeyAuthFactories` 将 `sk-ssh-ed25519@openssh.com` 与 `sk-ecdsa-sha2-nistp256@openssh.com`
     * 替换为客户端硬件签名工厂，同时 `defaultHostKeyFactories` 不受影响。
     */
    @Test
    @DisplayName("算法策略-客户端公钥认证注入 SK 签名工厂且不改变 HostKey 默认策略")
    fun testPubKeyAuthFactoriesUseSkClientSignersWithoutAlteringHostKeys() {
        val pubKeyFactories = SshAlgorithms.pubKeyAuthFactories().associateBy { it.name }
        assertEquals(SshSkSignatures.ED25519_SK_FACTORY, pubKeyFactories[SshSkKeys.KEY_TYPE_ED25519_SK])
        assertEquals(SshSkSignatures.ECDSA_SK_FACTORY, pubKeyFactories[SshSkKeys.KEY_TYPE_ECDSA_SK])

        val hostKeyDefaults = SshAlgorithms.defaultHostKeyFactories()
        assertFalse(SshSkSignatures.ED25519_SK_FACTORY in hostKeyDefaults)
        assertFalse(SshSkSignatures.ECDSA_SK_FACTORY in hostKeyDefaults)
    }

    private fun defaultPoliciesExcept(excluded: SshAlgorithmCategory): Map<String, String> {
        return SshAlgorithmCategory.entries.filter { it != excluded }.associate { category ->
            category.policyKey to SshAlgorithms.encodePolicy(SshAlgorithms.catalog(category).defaultPolicy())
        }
    }

    private fun host(extras: Map<String, String>): Host {
        return Host(
            name = "algorithm-test",
            protocol = "SSH",
            host = "localhost",
            port = 22,
            username = "test",
            authentication = Authentication.No.copy(type = AuthenticationType.Password),
            options = Options.Default.copy(extras = extras),
        )
    }
}
