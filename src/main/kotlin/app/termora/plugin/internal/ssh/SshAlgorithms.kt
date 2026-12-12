package app.termora.plugin.internal.ssh

import app.termora.Application
import app.termora.ssh.sk.SshSkSignatures
import kotlinx.serialization.Serializable
import org.apache.sshd.client.ClientBuilder
import org.apache.sshd.client.kex.DHGClient
import org.apache.sshd.common.NamedFactory
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.cipher.BuiltinCiphers
import org.apache.sshd.common.cipher.Cipher
import org.apache.sshd.common.compression.BuiltinCompressions
import org.apache.sshd.common.compression.Compression
import org.apache.sshd.common.kex.BuiltinDHFactories
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.kex.KeyExchangeFactory
import org.apache.sshd.common.mac.BuiltinMacs
import org.apache.sshd.common.mac.Mac
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.signature.Signature

internal enum class SshAlgorithmCategory(
    val policyKey: String,
) {
    KeyExchange("sshKeyExchangePolicy"),
    HostKey("sshHostKeyPolicy"),
    Cipher("sshCipherPolicy"),
    Mac("sshMacPolicy"),
    Compression("sshCompressionPolicy"),
}

@Serializable
internal data class SshAlgorithmPolicy(
    val version: Int = 1,
    val normal: List<String> = emptyList(),
    val warn: List<String> = emptyList(),
    val disabled: List<String> = emptyList(),
) {
    fun enabled(): List<String> = normal + warn

    fun normalized(available: List<String>): SshAlgorithmPolicy {
        val seen = mutableSetOf<String>()
        fun unique(values: List<String>): List<String> {
            return values.map(String::trim).filter(String::isNotEmpty).filter(seen::add)
        }

        val normalizedNormal = unique(normal)
        val normalizedWarn = unique(warn)
        val normalizedDisabled = unique(disabled).toMutableList()
        normalizedDisabled.addAll(available.filter(seen::add))
        return copy(
            version = 1,
            normal = normalizedNormal,
            warn = normalizedWarn,
            disabled = normalizedDisabled,
        )
    }
}

internal data class SshAlgorithmCatalog(
    val category: SshAlgorithmCategory,
    val available: List<String>,
    val minaDefaults: List<String>,
    val compatibilityWarnings: List<String>,
) {
    fun defaultPolicy(): SshAlgorithmPolicy {
        val normal = minaDefaults.filter { it in available }
        val warn = compatibilityWarnings.filter { it in available && it !in normal }
        val disabled = available.filter { it !in normal && it !in warn }
        return SshAlgorithmPolicy(normal = normal, warn = warn, disabled = disabled)
    }
}

internal data class SshAlgorithmWarning(
    val category: SshAlgorithmCategory,
    val algorithm: String,
)

internal object SshAlgorithms {
    const val CUSTOMIZED_KEY = "sshAlgorithmsCustomized"

    @Suppress("DEPRECATION")
    private val PUBKEY_AUTH_WARN_ALGORITHMS = listOf(
        BuiltinSignatures.rsa.getName(),
        BuiltinSignatures.rsa_cert.getName(),
    )

    @Suppress("DEPRECATION")
    private val PUBKEY_AUTH_DISABLED_ALGORITHMS = setOf(
        BuiltinSignatures.dsa.getName(),
        BuiltinSignatures.dsa_cert.getName(),
    )

    private val MANAGED_EXTRA_KEYS =
        SshAlgorithmCategory.entries.mapTo(mutableSetOf()) { it.policyKey } + CUSTOMIZED_KEY

    private val catalogs by lazy {
        SshAlgorithmCategory.entries.associateWith(::createCatalog)
    }

    fun managedExtraKeys(): Set<String> = MANAGED_EXTRA_KEYS

    fun isCustomized(extras: Map<String, String>): Boolean {
        return extras[CUSTOMIZED_KEY]?.toBooleanStrictOrNull() == true
    }

    fun isEffectivelyCustomized(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): Boolean {
        return isCustomized(extras) || isCustomized(globalExtras)
    }

    fun catalog(category: SshAlgorithmCategory): SshAlgorithmCatalog = catalogs.getValue(category)

    fun basePolicy(
        category: SshAlgorithmCategory,
        globalExtras: Map<String, String> = emptyMap(),
    ): SshAlgorithmPolicy {
        return if (isCustomized(globalExtras)) {
            policy(category, globalExtras)
        } else {
            catalog(category).defaultPolicy()
        }
    }

    fun policy(
        category: SshAlgorithmCategory,
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): SshAlgorithmPolicy {
        val catalog = catalog(category)
        val fallback = basePolicy(category, globalExtras)
        if (!isCustomized(extras)) {
            return fallback
        }

        decodePolicy(extras[category.policyKey])?.let { decoded ->
            return decoded.normalized(catalog.available)
        }

        return fallback
    }

    fun savedCustomPolicies(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): Map<SshAlgorithmCategory, SshAlgorithmPolicy> {
        val policies = mutableMapOf<SshAlgorithmCategory, SshAlgorithmPolicy>()
        val hasGlobalOverride = isCustomized(globalExtras)
        for (category in SshAlgorithmCategory.entries) {
            val catalog = catalog(category)
            val decoded = decodePolicy(extras[category.policyKey]) ?: continue
            val normalized = decoded.normalized(catalog.available)
            val matchesBase = if (hasGlobalOverride) {
                normalized == basePolicy(category, globalExtras)
            } else {
                // Compare raw decoded entries before normalized() appends newly introduced defaults to disabled.
                isDefaultSnapshot(decoded, catalog)
            }
            if (!matchesBase) {
                policies[category] = normalized
            }
        }
        return policies
    }

    fun filterCustomPolicies(
        policies: Map<SshAlgorithmCategory, SshAlgorithmPolicy>,
        globalExtras: Map<String, String> = emptyMap(),
    ): Map<SshAlgorithmCategory, SshAlgorithmPolicy> {
        val hasGlobalOverride = isCustomized(globalExtras)
        return policies.filter { (category, policy) ->
            val catalog = catalog(category)
            if (hasGlobalOverride) {
                policy.normalized(catalog.available) != basePolicy(category, globalExtras)
            } else {
                !isDefaultSnapshot(policy, catalog)
            }
        }
    }

    fun encodePolicy(policy: SshAlgorithmPolicy): String {
        return Application.ohMyJson.encodeToString(policy)
    }

    private fun decodePolicy(encoded: String?): SshAlgorithmPolicy? {
        if (encoded.isNullOrBlank()) return null
        return runCatching {
            Application.ohMyJson.decodeFromString<SshAlgorithmPolicy>(encoded)
        }.getOrNull()
    }

    private fun isDefaultSnapshot(policy: SshAlgorithmPolicy, catalog: SshAlgorithmCatalog): Boolean {
        val defaultPolicy = catalog.defaultPolicy()
        val available = catalog.available.toSet()
        val defaultNormal = defaultPolicy.normal.toSet()
        val defaultWarn = defaultPolicy.warn.toSet()
        val normal = policy.normal.map(String::trim).filter(String::isNotEmpty).distinct()
        val warn = policy.warn.map(String::trim).filter(String::isNotEmpty).distinct()
        val disabled = policy.disabled.map(String::trim).filter(String::isNotEmpty).distinct()

        if (defaultPolicy.normal.isNotEmpty() && normal.none { it in defaultNormal }) return false
        if (normal.any { it in available && it !in defaultNormal }) return false
        if (warn.any { it in available && it !in defaultWarn }) return false
        if (disabled.any { it in defaultNormal || it in defaultWarn }) return false

        return normal.filter { it in defaultNormal } == defaultPolicy.normal.filter { it in normal } &&
            warn.filter { it in defaultWarn } == defaultPolicy.warn.filter { it in warn }
    }

    fun hasAvailableEnabledAlgorithms(
        category: SshAlgorithmCategory,
        policy: SshAlgorithmPolicy,
    ): Boolean {
        val available = catalog(category).available.toSet()
        return policy.enabled().any { it in available }
    }

    fun keyExchangeFactories(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): List<KeyExchangeFactory> {
        return orderedFactories(
            allKeyExchangeFactories(),
            policy(SshAlgorithmCategory.KeyExchange, extras, globalExtras).enabled(),
        )
    }

    fun defaultHostKeyFactories(): List<NamedFactory<Signature>> {
        val defaults = ClientBuilder.setUpDefaultSignatureFactories(true).toMutableList()
        val defaultNames = defaults.mapTo(mutableSetOf()) { it.name }
        val extensions = BuiltinSignatures.getRegisteredExtensions()
            .filter { it.isSupported && it.name !in defaultNames }
        if (extensions.isNotEmpty()) {
            // 插在所有证书签名之后、普通主机密钥首位
            val insertIndex = defaults.indexOfFirst { !it.name.endsWith("-cert-v01@openssh.com") }
                .let { if (it >= 0) it else defaults.size }
            defaults.addAll(insertIndex, extensions)
        }
        return defaults
    }

    fun pubKeyAuthFactories(): List<NamedFactory<Signature>> {
        val supported = allHostKeyFactories()
            .filterNot { it.name in PUBKEY_AUTH_DISABLED_ALGORITHMS }
            .map { SshSkSignatures.clientSignatureFactory(it.name) ?: it }
        val (warn, normal) = supported.partition { isPubKeyAuthWarningAlgorithm(it.name) }
        return normal + warn
    }

    fun isPubKeyAuthWarningAlgorithm(algorithm: String): Boolean {
        return PUBKEY_AUTH_WARN_ALGORITHMS.any { it.equals(algorithm, ignoreCase = true) }
    }

    fun hostKeyFactories(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): List<NamedFactory<Signature>> {
        return orderedFactories(
            allHostKeyFactories(),
            policy(SshAlgorithmCategory.HostKey, extras, globalExtras).enabled(),
        )
    }

    fun cipherFactories(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): List<NamedFactory<Cipher>> {
        return orderedFactories(
            allCipherFactories(),
            policy(SshAlgorithmCategory.Cipher, extras, globalExtras).enabled(),
        )
    }

    fun macFactories(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): List<NamedFactory<Mac>> {
        return orderedFactories(
            allMacFactories(),
            policy(SshAlgorithmCategory.Mac, extras, globalExtras).enabled(),
        )
    }

    fun compressionFactories(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): List<NamedFactory<Compression>> {
        return orderedFactories(
            allCompressionFactories(),
            policy(SshAlgorithmCategory.Compression, extras, globalExtras).enabled(),
        )
    }

    fun negotiatedWarnings(
        extras: Map<String, String>,
        negotiated: Map<KexProposalOption, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): List<SshAlgorithmWarning> {
        if (!isEffectivelyCustomized(extras, globalExtras)) {
            return emptyList()
        }

        val proposals = mapOf(
            SshAlgorithmCategory.KeyExchange to listOf(KexProposalOption.ALGORITHMS),
            SshAlgorithmCategory.HostKey to listOf(KexProposalOption.SERVERKEYS),
            SshAlgorithmCategory.Cipher to listOf(KexProposalOption.C2SENC, KexProposalOption.S2CENC),
            SshAlgorithmCategory.Mac to listOf(KexProposalOption.C2SMAC, KexProposalOption.S2CMAC),
            SshAlgorithmCategory.Compression to listOf(KexProposalOption.C2SCOMP, KexProposalOption.S2CCOMP),
        )

        return proposals.flatMap { (category, options) ->
            val warnings = policy(category, extras, globalExtras).warn.toSet()
            options.mapNotNull { option ->
                negotiated[option]?.takeIf { it in warnings }?.let { SshAlgorithmWarning(category, it) }
            }
        }.distinct()
    }

    fun allowsDhGroup1(
        extras: Map<String, String>,
        globalExtras: Map<String, String> = emptyMap(),
    ): Boolean {
        if (!isEffectivelyCustomized(extras, globalExtras)) {
            return false
        }
        return BuiltinDHFactories.Constants.DIFFIE_HELLMAN_GROUP1_SHA1 in
                policy(SshAlgorithmCategory.KeyExchange, extras, globalExtras).enabled()
    }

    private fun createCatalog(category: SshAlgorithmCategory): SshAlgorithmCatalog {
        return when (category) {
            SshAlgorithmCategory.KeyExchange -> {
                val defaults = ClientBuilder.setUpDefaultKeyExchanges(true).map { it.name }
                val compatibility = legacyKeyExchangeFactories().map { it.name }
                val available = mergeNames(defaults, allKeyExchangeFactories().map { it.name })
                SshAlgorithmCatalog(category, available, defaults, compatibility)
            }

            SshAlgorithmCategory.HostKey -> {
                val defaults = defaultHostKeyFactories().map { it.name }
                val available = mergeNames(defaults, allHostKeyFactories().map { it.name })
                val compatibility = available.filter { it !in defaults }
                SshAlgorithmCatalog(category, available, defaults, compatibility)
            }

            SshAlgorithmCategory.Cipher -> {
                val defaults = ClientBuilder.setUpDefaultCiphers(true).map { it.name }
                val available = mergeNames(defaults, allCipherFactories().map { it.name })
                SshAlgorithmCatalog(category, available, defaults, emptyList())
            }

            SshAlgorithmCategory.Mac -> {
                val defaults = ClientBuilder.setUpDefaultMacs(true).map { it.name }
                val available = mergeNames(defaults, allMacFactories().map { it.name })
                SshAlgorithmCatalog(category, available, defaults, emptyList())
            }

            SshAlgorithmCategory.Compression -> {
                val defaults = ClientBuilder.setUpDefaultCompressionFactories(true).map { it.name }
                val compatibility = listOf(BuiltinCompressions.zlib.name, BuiltinCompressions.delayedZlib.name)
                val available = mergeNames(defaults, allCompressionFactories().map { it.name })
                SshAlgorithmCatalog(category, available, defaults, compatibility)
            }
        }
    }

    private fun allKeyExchangeFactories(): List<KeyExchangeFactory> {
        val factories = BuiltinDHFactories.entries.filter { it.isSupported }.map(ClientBuilder.DH2KEX::apply)
        return mergeFactories(ClientBuilder.setUpDefaultKeyExchanges(true), factories)
    }

    @Suppress("DEPRECATION")
    private fun legacyKeyExchangeFactories(): List<KeyExchangeFactory> {
        val available = allKeyExchangeFactories().map { it.name }.toSet()
        return listOf(
            DHGClient.newFactory(BuiltinDHFactories.dhg1),
            DHGClient.newFactory(BuiltinDHFactories.dhg14),
            DHGClient.newFactory(BuiltinDHFactories.dhgex),
        ).filter { it.name in available }
    }

    private fun allHostKeyFactories(): List<NamedFactory<Signature>> {
        return mergeFactories(
            defaultHostKeyFactories(),
            BuiltinSignatures.entries.filter { it.isSupported } +
                    BuiltinSignatures.getRegisteredExtensions().filter { it.isSupported },
        )
    }

    private fun allCipherFactories(): List<NamedFactory<Cipher>> {
        val available = BuiltinCiphers.entries.filter { it.isSupported && it != BuiltinCiphers.none }
        return mergeFactories(ClientBuilder.setUpDefaultCiphers(true), available)
    }

    private fun allMacFactories(): List<NamedFactory<Mac>> {
        return mergeFactories(
            ClientBuilder.setUpDefaultMacs(true),
            BuiltinMacs.entries.filter { it.isSupported },
        )
    }

    private fun allCompressionFactories(): List<NamedFactory<Compression>> {
        return mergeFactories(
            ClientBuilder.setUpDefaultCompressionFactories(true),
            BuiltinCompressions.entries.filter { it.isSupported },
        )
    }

    private fun mergeNames(first: List<String>, second: List<String>): List<String> {
        return (first + second).distinct()
    }

    private fun <T : NamedResource> mergeFactories(first: List<T>, second: List<T>): List<T> {
        return (first + second).distinctBy { it.name }
    }

    private fun <T : NamedResource> orderedFactories(factories: List<T>, order: List<String>): List<T> {
        val byName = factories.associateBy { it.name }
        return order.mapNotNull(byName::get).distinctBy { it.name }
    }
}
