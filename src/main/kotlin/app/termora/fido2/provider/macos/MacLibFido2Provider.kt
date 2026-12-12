package app.termora.fido2.provider.macos

import app.termora.fido2.Fido2CapabilityStatus
import app.termora.fido2.Fido2PermissionGuide
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.provider.libfido2.AbstractLibFido2Provider
import com.formdev.flatlaf.util.SystemInfo

/**
 * macOS external USB/NFC security key provider backed by bundled `libfido2.dylib`
 * (requires macOS 26 Tahoe or newer).
 *
 * Currently a clean compiling TODO stub.
 *
 * TODO(macos): Platform integration & packaging requirements:
 * 1. Native library bundling:
 *    - Build universal or per-arch (`arm64` / `x86_64`) `libfido2.dylib` + `libcbor.dylib` +
 *      `libcrypto.dylib` and bundle them under `dylib/fido2/` via `build.gradle.kts`.
 *    - Sign all bundled Mach-O dylibs during `:copy-dependencies` / `:jpackage` notarization, and
 *      record BSD-2-Clause / MIT / Apache-2.0 notices in `THIRDPARTY`.
 * 2. Hardened Runtime entitlement:
 *    - Include `com.apple.security.device.usb = true` in macOS `Entitlements.plist`.
 * 3. Input Monitoring TCC permission (`kIOReturnNotPermitted` / `0xE00002E2`):
 *    - macOS IOKit HID access to FIDO2 USB keys requires Input Monitoring consent for Termora.
 *    - When `fido_dev_open` or `fido_dev_info_manifest` fails with `kIOReturnNotPermitted` /
 *      `FIDO_ERR_TX` permission error, throw `Fido2Exception.PermissionDenied(guide = buildPermissionGuide(), ...)`
 *      directing the user to System Settings -> Privacy & Security -> Input Monitoring.
 */
internal class MacLibFido2Provider(
    private val isMacOsHost: () -> Boolean = { SystemInfo.isMacOS },
    private val osVersionSupplier: () -> String? = { System.getProperty("os.version") },
) : AbstractLibFido2Provider() {

    override val platformLabel: String = "macOS"

    override val nativeLibraryName: String = "libfido2.dylib"

    override fun checkOsVersionGate(): Fido2CapabilityStatus {
        if (!isMacOsHost()) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                detail = "macOS libfido2 provider is only supported on macOS",
            )
        }
        val versionStr = osVersionSupplier()
        val major = MacSshKeychainBindings.parseMacOsMajorVersion(versionStr)
        if (major == null || major < MacSshKeychainBindings.MIN_MACOS_MAJOR_VERSION) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.OS_VERSION_TOO_LOW,
                detail = "macOS ${MacSshKeychainBindings.MIN_MACOS_MAJOR_VERSION} (Tahoe) or newer is required; " +
                    "detected macOS ${versionStr ?: "unknown"}",
            )
        }
        return Fido2CapabilityStatus.available(detail = "macOS $versionStr")
    }

    override fun buildPermissionGuide(): Fido2PermissionGuide {
        return Fido2PermissionGuide(
            source = Fido2Source.EXTERNAL_USB,
            title = "macOS Input Monitoring Permission Required",
            summary = "macOS blocked USB HID access to your FIDO2 security key (kIOReturnNotPermitted).",
            steps = listOf(
                "Open System Settings -> Privacy & Security -> Input Monitoring.",
                "Enable Termora in the list of allowed applications.",
                "Restart Termora and retry the security key operation.",
            ),
            settingsUri = "x-apple.systempreferences:com.apple.preference.security?Privacy_ListenEvent",
        )
    }
}
