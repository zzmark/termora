package app.termora.ssh.sk

import app.termora.I18n
import app.termora.fido2.Fido2Algorithm
import app.termora.fido2.Fido2CapabilityStatus
import app.termora.fido2.Fido2Exception
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason

/**
 * 供密钥管理器与「设置 → SSH」共用的 FIDO2 本地化文案格式化辅助。
 */
internal object SshSkDisplay {

    fun sourceLabel(source: Fido2Source): String {
        return when (source) {
            Fido2Source.EXTERNAL_USB -> I18n.getString("termora.fido2.source.external-usb")
            Fido2Source.WINDOWS_HELLO -> I18n.getString("termora.fido2.source.windows-hello")
            Fido2Source.MAC_SECURE_ENCLAVE -> I18n.getString("termora.fido2.source.mac-secure-enclave")
        }
    }

    fun reasonLabel(reason: Fido2UnavailableReason): String {
        return when (reason) {
            Fido2UnavailableReason.OS_VERSION_TOO_LOW -> I18n.getString("termora.fido2.reason.os-version-too-low")
            Fido2UnavailableReason.LIBRARY_MISSING -> I18n.getString("termora.fido2.reason.library-missing")
            Fido2UnavailableReason.PERMISSION_DENIED -> I18n.getString("termora.fido2.reason.permission-denied")
            Fido2UnavailableReason.HARDWARE_UNAVAILABLE -> I18n.getString("termora.fido2.reason.hardware-unavailable")
            Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM -> I18n.getString("termora.fido2.reason.unsupported-by-platform")
            Fido2UnavailableReason.NOT_IMPLEMENTED -> I18n.getString("termora.fido2.reason.not-implemented")
        }
    }

    fun operationLabel(operation: Fido2Operation): String {
        return when (operation) {
            Fido2Operation.ENROLL -> I18n.getString("termora.fido2.operation.enroll")
            Fido2Operation.SIGN -> I18n.getString("termora.fido2.operation.sign")
            Fido2Operation.LIST_RESIDENT -> I18n.getString("termora.fido2.operation.list-resident")
            Fido2Operation.HMAC_SECRET -> I18n.getString("termora.fido2.operation.hmac-secret")
        }
    }

    fun algorithmLabel(algorithm: Fido2Algorithm): String {
        return SshSkKeys.toOhKeyPairType(algorithm)
    }

    fun statusDetail(status: Fido2CapabilityStatus): String {
        if (status.available) {
            return status.detail.ifBlank { I18n.getString("termora.fido2.status.available") }
        }
        val reasonText = status.reason?.let(::reasonLabel)
        val detail = status.detail.trim()
        return when {
            reasonText != null && detail.isNotBlank() -> "$reasonText: $detail"
            detail.isNotBlank() -> detail
            reasonText != null -> reasonText
            else -> I18n.getString("termora.fido2.status.unavailable")
        }
    }

    fun enrollUnavailableReason(
        capability: Fido2ProviderCapabilities?,
        algorithm: Fido2Algorithm,
    ): String? {
        if (capability == null) {
            return I18n.getString("termora.keymgr.fido2.no-source")
        }
        val enrollStatus = capability.operationStatus(Fido2Operation.ENROLL)
        if (!capability.available || !enrollStatus.available) {
            return statusDetail(if (!enrollStatus.available) enrollStatus else capability.status)
        }
        if (algorithm !in capability.supportedAlgorithms) {
            return I18n.getString(
                "termora.keymgr.fido2.algorithm-unsupported",
                sourceLabel(capability.source),
                algorithmLabel(algorithm),
            )
        }
        return null
    }

    fun formatException(error: Throwable): String {
        if (error is Fido2Exception.PermissionDenied && error.guide != null) {
            val guide = error.guide
            return buildString {
                append(guide.summary.ifBlank { error.message })
                if (guide.steps.isNotEmpty()) {
                    append("\n\n")
                    guide.steps.forEachIndexed { idx, step ->
                        if (idx > 0) append('\n')
                        append("${idx + 1}. $step")
                    }
                }
            }
        }
        return error.message?.takeIf { it.isNotBlank() } ?: error.toString()
    }
}
