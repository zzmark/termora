package app.termora.plugin.internal.ssh

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
import app.termora.Options
import org.apache.sshd.client.ClientBuilder
import org.apache.sshd.common.kex.BuiltinDHFactories
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.util.security.SecurityUtils
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Properties
import kotlin.test.*

class SshAlgorithmsTest {
    @Test
    fun `default policy starts with MINA priority and keeps compatibility algorithms in warning region`() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        val policy = catalog.defaultPolicy()

        assertEquals(catalog.minaDefaults, policy.normal)
        assertEquals(catalog.compatibilityWarnings, policy.warn)
        assertEquals(catalog.available.toSet(), (policy.normal + policy.warn + policy.disabled).toSet())
    }

    @Test
    fun `new algorithms are added to disabled while missing algorithms are preserved`() {
        val policy = SshAlgorithmPolicy(
            normal = listOf("removed-algorithm"),
            warn = listOf("warning-algorithm"),
        )

        val normalized = policy.normalized(listOf("new-algorithm"))

        assertEquals(listOf("removed-algorithm"), normalized.normal)
        assertEquals(listOf("warning-algorithm"), normalized.warn)
        assertEquals(listOf("new-algorithm"), normalized.disabled)
    }

    @Test
    fun `legacy reordered list migrates to enabled custom policy`() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
        val reordered = catalog.minaDefaults.reversed()
        val extras = mapOf(SshAlgorithmCategory.Cipher.legacyOrderKey to reordered.joinToString(","))

        assertTrue(SshAlgorithms.isCustomized(extras))
        val policy = SshAlgorithms.policy(SshAlgorithmCategory.Cipher, extras)
        assertEquals(reordered, policy.normal)
        assertTrue(policy.warn.isEmpty())
    }

    @Test
    fun `client applies only enabled algorithms in configured priority`() {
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

    @Test
    fun `customization off delegates to MINA defaults`() {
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

    @Test
    fun `negotiated warning is reported once for both directions`() {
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

    @Test
    fun `invalid saved version falls back to automatic`() {
        assertEquals(SshVersion.Auto, SshAlgorithms.version(mapOf(SshAlgorithms.VERSION_KEY to "future-version")))
    }

    @Test
    fun `bouncycastle is registered and post-quantum KEX algorithms are available`() {
        assertTrue(SecurityUtils.isBouncyCastleRegistered())

        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange)
        assertTrue("mlkem768x25519-sha256" in catalog.available)
        assertTrue("sntrup761x25519-sha512@openssh.com" in catalog.available)
        assertTrue("mlkem768x25519-sha256" in catalog.minaDefaults)
        assertTrue("sntrup761x25519-sha512@openssh.com" in catalog.minaDefaults)
    }

    @Test
    fun `uncustomized stale snapshot shows live defaults and is discarded from saved overrides`() {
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

    @Test
    fun `disabled customization still preserves genuine custom policy overrides`() {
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

    @Test
    fun `customized pre-BC policy keeps newly added post-quantum algorithms disabled`() {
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

    @Test
    fun `filterCustomPolicies retains disabled defaults and drops untouched defaults`() {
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

    @Test
    fun `three layer inheritance applies global settings when host is uncustomized and lets host override`() {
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

    @Test
    fun `algorithm order panel blocks moving the last available enabled algorithm into disabled`() {
        val catalog = SshAlgorithms.catalog(SshAlgorithmCategory.Compression)
        val first = catalog.available.first()
        val second = catalog.available.drop(1).first()
        val panel = AlgorithmOrderPanel(catalog)
        panel.setCustomizationEnabled(true)

        panel.setPolicy(
            SshAlgorithmPolicy(
                warn = listOf(first),
                disabled = catalog.available.filter { it != first },
            )
        )
        val onlyAlgIndex = panel.indexOfAlgorithm(first)
        val disabledMarkerIndex = panel.indexOfDisabledMarker()
        assertFalse(panel.canMoveForTest(onlyAlgIndex, disabledMarkerIndex))
        assertFalse(panel.canMoveForTest(disabledMarkerIndex, onlyAlgIndex))

        panel.setPolicy(
            SshAlgorithmPolicy(
                normal = listOf(first),
                warn = listOf(second),
                disabled = catalog.available.filter { it != first && it != second },
            )
        )
        val secondIndex = panel.indexOfAlgorithm(second)
        val twoDisabledIndex = panel.indexOfDisabledMarker()
        assertTrue(panel.canMoveForTest(secondIndex, twoDisabledIndex))
    }

    @Test
    fun `new ssh settings i18n keys exist across all bundles`() {
        val keys = listOf(
            "termora.new-host.ssh.customized-description-global",
            "termora.new-host.ssh.restore-upper-defaults",
            "termora.new-host.ssh.agent-default-with-value",
            "termora.new-host.ssh.agent-default-system",
            "termora.settings.ssh.agent-default",
            "termora.settings.ssh.agent-system-default",
            "termora.settings.ssh.agent-description",
            "termora.settings.ssh.algorithms-customized",
            "termora.settings.ssh.algorithms-customized-description",
        )
        val bundlePaths = listOf(
            "i18n/messages.properties",
            "i18n/messages_zh_CN.properties",
            "i18n/messages_zh_TW.properties",
            "i18n/messages_de_DE.properties",
            "i18n/messages_pt_BR.properties",
            "i18n/messages_ru_RU.properties",
        )

        val classLoader = Thread.currentThread().contextClassLoader
        for (path in bundlePaths) {
            val properties = Properties()
            val stream = assertNotNull(classLoader.getResourceAsStream(path), "Missing resource $path")
            stream.use { input ->
                InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                    properties.load(reader)
                }
            }
            for (key in keys) {
                val value = properties.getProperty(key)
                assertNotNull(value, "Missing key $key in $path")
                assertTrue(value.isNotBlank(), "Blank key $key in $path")
            }
        }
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
