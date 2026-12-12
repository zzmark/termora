package app.termora.fido2.provider.macos

/**
 * JNA bindings stub for Apple's built-in `/usr/lib/ssh-keychain.dylib` OpenSSH `sk-api` provider
 * and macOS `sc_auth` Secure Enclave identity CLI (macOS 26 Tahoe+).
 *
 * TODO(macos): Implement dynamic bindings on a macOS 26+ host:
 *
 * 1. Library path & ABI check (`/usr/lib/ssh-keychain.dylib`):
 *    - Verify `/usr/lib/ssh-keychain.dylib` exists and loads cleanly via JNA
 *      (`Native.load("/usr/lib/ssh-keychain.dylib", MacSshKeychainLibrary::class.java)`).
 *    - Call `uint32_t sk_api_version(void)` and verify the major version matches OpenSSH `sk-api.h`:
 *      `SSH_SK_VERSION_MAJOR = 0x000a0000`, `SSH_SK_VERSION_MAJOR_MASK = 0xffff0000`
 *      (`(version and 0xFFFF0000.toInt()) == 0x000A0000`).
 *    - Zero extra macOS app entitlements are required for `/usr/lib/ssh-keychain.dylib` + `sc_auth`.
 *
 * 2. OpenSSH `sk-api.h` C structs to map with `@Structure.FieldOrder`:
 *    - `struct sk_option { char *name; char *value; uint8_t required; };`
 *    - `struct sk_sign_response { uint8_t flags; uint32_t counter; uint8_t *sig_r; size_t sig_r_len; uint8_t *sig_s; size_t sig_s_len; };`
 *    - `struct sk_resident_key { uint32_t alg; size_t slot; char *application; struct sk_enroll_response key; uint8_t flags; uint8_t *user_id; size_t user_id_len; };`
 *      (where `struct sk_enroll_response` holds `flags`, `public_key`, `public_key_len`,
 *      `key_handle`, `key_handle_len`, `signature`, `signature_len`, `attestation_cert`,
 *      `attestation_cert_len`, `authdata`, `authdata_len`; verify exact `sk-api.h` version 10 layout
 *      on macOS 26!).
 *
 * 3. Native C functions exported by `/usr/lib/ssh-keychain.dylib`:
 *    - `uint32_t sk_api_version(void)`
 *    - `int sk_sign(uint32_t alg, const uint8_t *data, size_t data_len, const char *application, const uint8_t *key_handle, size_t key_handle_len, uint8_t flags, const char *pin, struct sk_option **options, struct sk_sign_response **sign_response)`
 *      (Note: `alg = SSH_SK_ECDSA = 0x00` for Secure Enclave P-256; check whether Apple's `sk_sign`
 *      expects raw `data` or pre-hashed `SHA256(data)` per `sk-api.h` v10! In OpenSSH `sk-api.h`
 *      `sk_sign` takes `const uint8_t *data, size_t data_len` and hashes internally; verify on macOS 26!)
 *    - `int sk_load_resident_keys(const char *pin, struct sk_option **options, struct sk_resident_key ***rks, size_t *nrks)`
 *    - Free returned C allocations using `free(...)` matching `sk-api.h` ownership rules.
 *
 * 4. Key creation via `sc_auth` (`sk_enroll` is NOT implemented by Apple's `ssh-keychain.dylib`):
 *    - Run `/usr/sbin/sc_auth create-ctk-identity -l <label> -k p-256-ne -t bio`
 *      (or `-t none` / `-t bio` according to user verification option; Secure Enclave supports
 *      NIST P-256 (`p-256-ne`) only, NOT Ed25519).
 *    - After `sc_auth` completes, call `sk_load_resident_keys(...)` to retrieve the newly created
 *      key's `key_handle` and 65-byte uncompressed P-256 `public_key` matching `<label>`.
 */
internal object MacSshKeychainBindings {
    const val MIN_MACOS_MAJOR_VERSION = 26
    const val DYLIB_PATH = "/usr/lib/ssh-keychain.dylib"
    const val SC_AUTH_PATH = "/usr/sbin/sc_auth"
    const val SSH_SK_VERSION_MAJOR_MASK = 0xFFFF0000.toInt()
    const val SSH_SK_VERSION_MAJOR_10 = 0x000A0000
    const val SSH_SK_ALG_ECDSA = 0x00

    /**
     * Parses the major version number from a macOS version string such as `"26.0"`, `"26.1.2"`,
     * or `"15.4.1"`. Returns `null` if the string cannot be parsed.
     */
    fun parseMacOsMajorVersion(osVersion: String?): Int? {
        if (osVersion.isNullOrBlank()) return null
        val majorToken = osVersion.trim().substringBefore('.')
        return majorToken.toIntOrNull()
    }
}
