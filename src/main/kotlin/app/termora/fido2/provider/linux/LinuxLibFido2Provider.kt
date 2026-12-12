package app.termora.fido2.provider.linux

import app.termora.fido2.Fido2CapabilityStatus
import app.termora.fido2.Fido2PermissionGuide
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.provider.libfido2.AbstractLibFido2Provider
import com.formdev.flatlaf.util.SystemInfo

/**
 * Linux external USB/NFC security key provider backed by `libfido2.so.1` (>= 1.8) over
 * `/dev/hidraw*` (requires Linux kernel >= 4.19).
 *
 * Currently a clean compiling TODO stub.
 *
 * TODO(linux): Platform integration & permission requirements:
 * 1. Native library loading:
 *    - Prefer system `libfido2.so.1` (>= 1.8, e.g., Debian/Ubuntu `libfido2-1`, Fedora `libfido2`,
 *      Arch `libfido2`), or fall back to an optional bundled `libfido2.so.1`.
 *    - Verify required >= 1.8 symbols (`fido_cred_set_clientdata`, `fido_assert_set_clientdata`,
 *      `fido_credman_get_dev_rp`, `fido_credman_get_dev_rk`).
 * 2. Device node permissions (`/dev/hidraw*` & `udev` `TAG+="uaccess"`):
 *    - Standard Linux desktop users require a udev rule (typically `/etc/udev/rules.d/70-u2f.rules`
 *      or distro `libfido2` udev rules with `TAG+="uaccess"`) to open `/dev/hidraw*` without root.
 *    - When `fido_dev_open` fails with `EACCES` (or `/dev/hidraw*` devices exist but cannot be
 *      opened for read/write), throw `Fido2Exception.PermissionDenied(guide = buildPermissionGuide(), ...)`.
 */
internal class LinuxLibFido2Provider(
    private val isLinuxHost: () -> Boolean = { SystemInfo.isLinux },
    private val kernelReleaseSupplier: () -> String? = { System.getProperty("os.version") },
) : AbstractLibFido2Provider() {

    override val platformLabel: String = "Linux"

    override val nativeLibraryName: String = "libfido2.so.1"

    override fun checkOsVersionGate(): Fido2CapabilityStatus {
        if (!isLinuxHost()) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                detail = "Linux libfido2 provider is only supported on Linux",
            )
        }
        val release = kernelReleaseSupplier()
        val parsed = parseKernelMajorMinor(release)
        if (parsed == null || !isKernelSupported(parsed.first, parsed.second)) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.OS_VERSION_TOO_LOW,
                detail = "Linux kernel $MIN_KERNEL_MAJOR.$MIN_KERNEL_MINOR+ is required; " +
                    "detected ${release ?: "unknown"}",
            )
        }
        return Fido2CapabilityStatus.available(detail = "Linux kernel $release")
    }

    override fun buildPermissionGuide(): Fido2PermissionGuide {
        return Fido2PermissionGuide(
            source = Fido2Source.EXTERNAL_USB,
            title = "Linux Security Key udev Permission Required",
            summary = "Permission denied (EACCES) accessing /dev/hidraw* for your FIDO2 security key.",
            steps = listOf(
                "Install your distribution's libfido2 udev rules (e.g. libfido2-udev / fido2-tools) or create /etc/udev/rules.d/70-u2f.rules with TAG+=\"uaccess\".",
                "Reload rules with: sudo udevadm control --reload-rules && sudo udevadm trigger",
                "Unplug and reconnect your security key, then retry.",
            ),
        )
    }

    companion object {
        const val MIN_KERNEL_MAJOR = 4
        const val MIN_KERNEL_MINOR = 19

        fun parseKernelMajorMinor(release: String?): Pair<Int, Int>? {
            if (release.isNullOrBlank()) return null
            val match = Regex("^(\\d+)\\.(\\d+)").find(release.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            return major to minor
        }

        fun isKernelSupported(major: Int, minor: Int): Boolean {
            return major > MIN_KERNEL_MAJOR || (major == MIN_KERNEL_MAJOR && minor >= MIN_KERNEL_MINOR)
        }
    }
}
