package app.termora.fido2.provider.libfido2

/**
 * JNA bindings stub for `libfido2` (>= 1.8), shared by macOS (`libfido2.dylib`) and Linux
 * (`libfido2.so.1`) external USB/NFC security key providers.
 *
 * NOTE: Windows intentionally does NOT use `libfido2` or raw HID; Windows exclusively uses
 * `webauthn.dll` via [app.termora.fido2.provider.windows.WinWebAuthnProvider].
 *
 * TODO(macos, linux): Replace this stub with a complete JNA `Library` interface binding `libfido2`:
 *
 * 1. Library loading & minimum version gate (`libfido2 >= 1.8`):
 *    - macOS: load bundled `dylib/fido2/libfido2.dylib` (alongside `libcbor` + `libcrypto`,
 *      signed & notarized in `build.gradle.kts`, BSD-2-Clause listed in `THIRDPARTY`).
 *    - Linux: load system `libfido2.so.1` via `Native.load("fido2", LibFido2Library::class.java)`,
 *      optionally falling back to a bundled copy if present.
 *    - Probe required >= 1.8 symbols (`fido_cred_set_clientdata`, `fido_assert_set_clientdata`,
 *      `fido_credman_get_dev_rp`, `fido_credman_get_dev_rk`) via `NativeLibrary.getFunction(...)`;
 *      if missing, report `Fido2UnavailableReason.LIBRARY_MISSING`.
 *
 * 2. Initialization & device enumeration:
 *    - `void fido_init(int flags)` (call once with `0`; `FIDO_DEBUG = 0x01` optional for diagnostics)
 *    - `fido_dev_info_t *fido_dev_info_new(size_t n)`
 *    - `int fido_dev_info_manifest(fido_dev_info_t *devlist, size_t ilen, size_t *olen)`
 *    - `const fido_dev_info_t *fido_dev_info_ptr(const fido_dev_info_t *devlist, size_t i)`
 *    - `const char *fido_dev_info_path(const fido_dev_info_t *di)`
 *    - `const char *fido_dev_info_product_string(const fido_dev_info_t *di)`
 *    - `const char *fido_dev_info_manufacturer_string(const fido_dev_info_t *di)`
 *    - `int16_t fido_dev_info_vendor(const fido_dev_info_t *di)`
 *    - `int16_t fido_dev_info_product(const fido_dev_info_t *di)`
 *    - `void fido_dev_info_free(fido_dev_info_t **devlist_p, size_t n)`
 *
 * 3. Device lifecycle & cancellation:
 *    - `fido_dev_t *fido_dev_new(void)`
 *    - `int fido_dev_open(fido_dev_t *dev, const char *path)`
 *    - `int fido_dev_close(fido_dev_t *dev)`
 *    - `void fido_dev_free(fido_dev_t **dev_p)`
 *    - `int fido_dev_cancel(fido_dev_t *dev)` (wire into `CancelContext.registerCancelHandler`)
 *    - `bool fido_dev_is_fido2(const fido_dev_t *dev)`
 *    - `int fido_dev_get_retry_count(fido_dev_t *dev, int *retries)`
 *
 * 4. Credential creation (`ENROLL`):
 *    - `fido_cred_t *fido_cred_new(void)`
 *    - `int fido_cred_set_type(fido_cred_t *cred, int cose_alg)` (`COSE_EDDSA = -8`, `COSE_ES256 = -7`)
 *    - `int fido_cred_set_rp(fido_cred_t *cred, const char *id, const char *name)`
 *    - `int fido_cred_set_user(fido_cred_t *cred, const unsigned char *user_id, size_t user_id_len, const char *name, const char *display_name, const char *icon)`
 *    - `int fido_cred_set_clientdata(fido_cred_t *cred, const unsigned char *data, size_t len)`
 *      (CRITICAL: use `fido_cred_set_clientdata`, NOT `fido_cred_set_clientdata_hash`, so raw bytes
 *      are hashed once by `libfido2`!)
 *    - `int fido_cred_set_rk(fido_cred_t *cred, fido_opt_t rk)` (`FIDO_OPT_OMIT = 0`, `FIDO_OPT_FALSE = 1`, `FIDO_OPT_TRUE = 2`)
 *    - `int fido_cred_set_uv(fido_cred_t *cred, fido_opt_t uv)`
 *    - `int fido_dev_make_cred(fido_dev_t *dev, fido_cred_t *cred, const char *pin)`
 *    - `const unsigned char *fido_cred_id_ptr(const fido_cred_t *cred)` / `size_t fido_cred_id_len(...)`
 *    - `const unsigned char *fido_cred_pubkey_ptr(const fido_cred_t *cred)` / `size_t fido_cred_pubkey_len(...)`
 *      (Note: for ES256, `fido_cred_pubkey_ptr` returns 64-byte `x[32] || y[32]` WITHOUT `0x04` prefix;
 *      prepend `0x04` to produce the 65-byte SEC1 uncompressed point required by `Fido2Credential`!)
 *    - `uint8_t fido_cred_flags(const fido_cred_t *cred)`
 *    - `void fido_cred_free(fido_cred_t **cred_p)`
 *
 * 5. Assertion signing (`SIGN`):
 *    - `fido_assert_t *fido_assert_new(void)`
 *    - `int fido_assert_set_rp(fido_assert_t *assert, const char *id)`
 *    - `int fido_assert_set_clientdata(fido_assert_t *assert, const unsigned char *data, size_t len)`
 *      (CRITICAL: pass raw unhashed `request.message` so `libfido2` hashes it ONCE with SHA-256!)
 *    - `int fido_assert_allow_cred(fido_assert_t *assert, const unsigned char *ptr, size_t len)`
 *    - `int fido_assert_set_up(fido_assert_t *assert, fido_opt_t up)`
 *    - `int fido_assert_set_uv(fido_assert_t *assert, fido_opt_t uv)`
 *    - `int fido_dev_get_assert(fido_dev_t *dev, fido_assert_t *assert, const char *pin)`
 *    - `const unsigned char *fido_assert_sig_ptr(const fido_assert_t *assert, size_t idx)` / `size_t fido_assert_sig_len(...)`
 *      (For Ed25519: 64-byte raw sig; for ES256: ASN.1 DER -> convert via `CborCoseParser.derEcdsaToRaw64`!)
 *    - `uint8_t fido_assert_flags(const fido_assert_t *assert, size_t idx)`
 *    - `uint32_t fido_assert_sigcount(const fido_assert_t *assert, size_t idx)`
 *    - `void fido_assert_free(fido_assert_t **assert_p)`
 *
 * 6. Resident key enumeration (`LIST_RESIDENT`, OpenSSH `ssh-keygen -K` equivalent):
 *    - `fido_credman_rp_t *fido_credman_rp_new(void)` / `fido_credman_get_dev_rp(dev, rp, pin)` / `fido_credman_rp_free`
 *    - `fido_credman_rk_t *fido_credman_rk_new(void)` / `fido_credman_get_dev_rk(dev, rp_id, rk, pin)` / `fido_credman_rk_count` / `fido_credman_rk` / `fido_credman_rk_free`
 *
 * 7. Error codes (`fido/err.h`):
 *    - `FIDO_OK = 0`
 *    - `FIDO_ERR_KEEPALIVE_CANCEL = 0x2d` -> `Fido2Exception.Cancelled`
 *    - `FIDO_ERR_NO_CREDENTIALS = 0x2e` -> `Fido2Exception.OperationFailed` (connected security key does not match handle)
 *    - `FIDO_ERR_PIN_INVALID = 0x31` -> `Fido2Exception.PinInvalid`
 *    - `FIDO_ERR_PIN_BLOCKED = 0x32` / `FIDO_ERR_PIN_AUTH_BLOCKED = 0x34` -> `Fido2Exception.PinInvalid` (retriesRemaining = 0)
 *    - `FIDO_ERR_PIN_REQUIRED = 0x36` -> prompt via `interaction.requestPin(retriesRemaining)` and retry
 *    - `const char *fido_strerr(int n)`
 * 8. `hmac-secret` extension (`HMAC_SECRET`):
 *    - `FIDO_EXT_HMAC_SECRET = 0x01`
 *    - `int fido_cred_set_extensions(fido_cred_t *cred, int flags)`
 *    - `int fido_assert_set_extensions(fido_assert_t *assert, int flags)`
 *    - `int fido_assert_set_hmac_salt(fido_assert_t *assert, const unsigned char *ptr, size_t len)` (`len == 32`)
 *    - `const unsigned char *fido_assert_hmac_secret_ptr(const fido_assert_t *assert, size_t idx)` /
 *      `size_t fido_assert_hmac_secret_len(const fido_assert_t *assert, size_t idx)`
 */
internal object LibFido2Bindings {
    const val MIN_LIBFIDO2_VERSION = "1.8.0"

    const val FIDO_EXT_HMAC_SECRET = 0x01

    const val FIDO_OK = 0
    const val FIDO_ERR_KEEPALIVE_CANCEL = 0x2D
    const val FIDO_ERR_NO_CREDENTIALS = 0x2E
    const val FIDO_ERR_PIN_INVALID = 0x31
    const val FIDO_ERR_PIN_BLOCKED = 0x32
    const val FIDO_ERR_PIN_AUTH_BLOCKED = 0x34
    const val FIDO_ERR_PIN_REQUIRED = 0x36

    const val FIDO_OPT_OMIT = 0
    const val FIDO_OPT_FALSE = 1
    const val FIDO_OPT_TRUE = 2
}
