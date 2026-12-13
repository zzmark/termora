# macOS 与 Linux FIDO2 实现指南

当前分支已在 Windows 11 22H2+ 上完整实现基于 `webauthn.dll` 的 FIDO2 能力，并将 macOS（>= 26 Tahoe）与 Linux 的 Provider 及原生绑定预留为可编译的 TODO 桩实现。本手册提供完整的技术接口、C 结构体布局、打包签名与权限处理指引，供后续在 macOS 26 与 Linux 真机上直接补全实现与验收，功能背景见 [FIDO2 硬件安全密钥与 SSH-SK 认证](../features/fido2.md)。

## 待补全的 TODO 桩文件清单

以下 6 个文件均位于 `src/main/kotlin/app/termora/fido2/provider/` 下且保持 `internal` 可见性，实现时须继续遵守两项架构约束：**包内严禁引入 `org.apache.sshd.*`**；**公钥与签名格式须与 `Fido2Models` 契约完全一致**（Ed25519 公钥 32B / 签名 64B；ECDSA P-256 公钥 65B `0x04 || x[32] || y[32]` / 签名由 DER 解析为无符号 `r`、`s`）。

| 文件路径 | 核心类 / 对象 | 现有桩成员与待补全方法 | 实现职责 |
| --- | --- | --- | --- |
| `macos/MacSshKeychainBindings.kt` | `MacSshKeychainBindings` | 已有版本解析与路径常量（`DYLIB_PATH`、`SC_AUTH_PATH`）；待补全动态库加载、符号探测、`sk_api_version`、`sk_sign`、`sk_load_resident_keys` 与结构体映射 | 通过 JNA 绑定 `/usr/lib/ssh-keychain.dylib` 导出的 OpenSSH `sk-api` 接口及原生内存释放 |
| `macos/MacSecureEnclaveProvider.kt` | `MacSecureEnclaveProvider` | `checkOsVersionGate()` 已实现（macOS >= 26，可增强 `NSProcessInfo` / `sw_vers` 探测）；待补全 `probeRuntimeCapabilities()`、`doEnroll()`、`doSign()`、`doListResident()` | 组合 `/usr/sbin/sc_auth create-ctk-identity` 与 `ssh-keychain.dylib` 实现 Touch ID 安全隔区密钥 |
| `libfido2/LibFido2Bindings.kt` | `LibFido2Bindings` | 已有错误码、`FIDO_EXT_HMAC_SECRET` 与 `fido_opt_t` 常量；待补全 `fido_init`、`fido_dev_info_*`、`fido_dev_*`、`fido_cred_*`、`fido_assert_*`、`fido_credman_*`、`fido_assert_set_hmac_salt`、`fido_assert_hmac_secret_*`、`fido_strerr` 的 JNA 接口 | 统一声明 macOS 与 Linux 复用的 `libfido2` C API、常量及错误码 |
| `libfido2/AbstractLibFido2Provider.kt` | `AbstractLibFido2Provider` | 已有抽象钩子 `platformLabel`、`nativeLibraryName`、`buildPermissionGuide()`；待补全 `probeRuntimeCapabilities()`、`doEnroll()`、`doSign()`、`doListResident()`、`doEnrollHmacSecret()`、`doEvaluateHmacSecret()`（并可新增 `loadLibrary()` / `mapOpenError()` 扩展点） | 实现跨平台共享的设备发现与选择、注册、签名、常驻密钥列举、`hmac-secret` 扩展、PIN 重试循环与 `fido_dev_cancel` 取消 |
| `macos/MacLibFido2Provider.kt` | `MacLibFido2Provider` | `checkOsVersionGate()` 与 `buildPermissionGuide()` 已实现；待对接随包 `libfido2.dylib` 加载与 `kIOReturnNotPermitted` 权限错误识别 | 校验 macOS >= 26，加载随包 `dylib/fido2/libfido2.dylib`，将 `kIOReturnNotPermitted` 映射为 Input Monitoring 权限引导 |
| `linux/LinuxLibFido2Provider.kt` | `LinuxLibFido2Provider` | `checkOsVersionGate()`（内核 >= 4.19）与 `buildPermissionGuide()` 已实现；待对接系统 `libfido2.so.1` 加载与 `EACCES` 权限错误识别 | 校验 Linux 内核 >= 4.19，加载 `libfido2.so.1`，检测 `/dev/hidraw*` 的 `EACCES` 并输出 `udev` 规则引导 |

## A. macOS >= 26 Secure Enclave（`MacSecureEnclaveProvider`）

### A.1 系统版本门禁（macOS >= 26）

`MacSecureEnclaveProvider` 与 `MacLibFido2Provider` 均要求 **macOS 主版本号 >= 26（Tahoe）**，建议按以下顺序获取主版本号，避免被兼容模式误导：

1. **首选 `NSProcessInfo`**：通过 JNA 调用 Objective-C runtime（`libobjc.A.dylib`）读取 `NSProcessInfo.processInfo.operatingSystemVersion`（返回 `NSOperatingSystemVersion { NSInteger majorVersion; NSInteger minorVersion; NSInteger patchVersion; }`），结果最准确且不受 `SYSTEM_VERSION_COMPAT` 环境变量影响。
2. **兜底 `sw_vers -productVersion`**：当 Objective-C 探测失败时执行 `/usr/bin/sw_vers -productVersion`，按 `.` 分割后将首段转为整数比较（如 `26.0.1` 解析为 `26`，严禁做字符串字典序比较）。
3. **慎用 `System.getProperty("os.version")`**：若进程继承了 `SYSTEM_VERSION_COMPAT=1`，该属性可能返回 `10.16` 导致误判，仅在确认首段 `>= 26` 时可作快速路径。

当主版本号 `< 26` 时直接返回 `Fido2CapabilityStatus(available = false, reason = Fido2UnavailableReason.OS_VERSION_TOO_LOW, detail = ...)`，不再加载原生库。

### A.2 `/usr/lib/ssh-keychain.dylib` 动态符号探测与版本校验

> macOS Big Sur 起系统动态库收纳于 dyld shared cache，`/usr/lib/ssh-keychain.dylib` 在文件系统上**通常不存在实体文件**。探测时**切勿调用 `File("/usr/lib/ssh-keychain.dylib").exists()`**，必须直接通过 `NativeLibrary.getInstance("/usr/lib/ssh-keychain.dylib")`（底层走 `dlopen`）加载。

加载成功后依次完成两步校验：

1. **符号探测**：使用 `nativeLibrary.getFunction(name)` 逐一检查以下 3 个导出符号存在（任一缺失视为当前系统未提供 OpenSSH SK 接口，返回 `LIBRARY_MISSING` 或 `OS_VERSION_TOO_LOW`）：
   - `sk_api_version`
   - `sk_sign`
   - `sk_load_resident_keys`
2. **API 主版本校验**：调用 `sk_api_version()` 并按 OpenSSH `sk-api.h` 掩码比对：

```c
#define SSH_SK_VERSION_MAJOR      0x000a0000U /* API v10 (OpenSSH 9.1+) */
#define SSH_SK_VERSION_MAJOR_MASK 0xffff0000U

uint32_t ver = sk_api_version();
if ((ver & SSH_SK_VERSION_MAJOR_MASK) != (SSH_SK_VERSION_MAJOR & SSH_SK_VERSION_MAJOR_MASK)) {
    /* 不兼容主版本：拒绝调用并把实际版本号写入 apiDetail 供排查 */
}
```

- **为何必须严格核对主版本**：OpenSSH 9.1 将主版本从 `0x00090000` 升级至 `0x000a0000` 时，把 `sk_sign` 的 `data` 参数改为**原始未哈希消息**并调整了结构体定义。在 macOS 26 真机联调时，先确认 `sk_api_version()` 实际返回值（预期主版本 `0x000a0000`），并核对系统 `ssh -V` 与 `nm` 导出行为，避免结构体错位导致崩溃或验签失败。
- 同时验证 `/usr/sbin/sc_auth` 存在且可执行，并将 `apiDetail` 记为类似 `ssh-keychain.dylib (sk_api_version=0x000a0000)`，供「设置 → SSH」自检面板展示。

### A.3 OpenSSH `sk-api.h` 精确 C 签名与结构体布局

以下定义对应 OpenSSH `sk-api.h`（`SSH_SK_VERSION_MAJOR == 0x000a0000`），macOS 64 位（`arm64` / `x86_64`，LP64 模型）中 `size_t` 与指针均为 8 字节：

```c
/* 算法常量 */
#define SSH_SK_ECDSA                 0x00U
#define SSH_SK_ED25519               0x01U

/* 标志位常量 */
#define SSH_SK_USER_PRESENCE_REQD    0x01U
#define SSH_SK_USER_VERIFICATION_REQD 0x04U
#define SSH_SK_FORCE_OPERATION       0x10U
#define SSH_SK_RESIDENT_KEY          0x20U

/* 错误码常量 */
#define SSH_SK_ERR_GENERAL           -1
#define SSH_SK_ERR_UNSUPPORTED       -2
#define SSH_SK_ERR_PIN_REQUIRED      -3
#define SSH_SK_ERR_DEVICE_NOT_FOUND  -4
#define SSH_SK_ERR_CREDENTIAL_EXISTS -5

struct sk_option {
    char *name;
    char *value;
    uint8_t required;
};

struct sk_enroll_response {
    uint8_t flags;
    uint8_t *public_key;
    size_t public_key_len;
    uint8_t *key_handle;
    size_t key_handle_len;
    uint8_t *signature;
    size_t signature_len;
    uint8_t *attestation_cert;
    size_t attestation_cert_len;
    uint8_t *authdata;
    size_t authdata_len;
};

struct sk_sign_response {
    uint8_t flags;
    uint32_t counter;
    uint8_t *sig_r;
    size_t sig_r_len;
    uint8_t *sig_s;
    size_t sig_s_len;
};

struct sk_resident_key {
    uint32_t alg;
    size_t slot;
    char *application;
    struct sk_enroll_response key; /* 值内联结构体，非指针！ */
    uint8_t flags;
    uint8_t *user_id;
    size_t user_id_len;
};

uint32_t sk_api_version(void);

int sk_sign(uint32_t alg,
    const uint8_t *data, size_t data_len,
    const char *application,
    const uint8_t *key_handle, size_t key_handle_len,
    uint8_t flags,
    const char *pin,
    struct sk_option **options,
    struct sk_sign_response **sign_response);

int sk_load_resident_keys(const char *pin,
    struct sk_option **options,
    struct sk_resident_key ***rks,
    size_t *nrks);
```

JNA 映射要点：

- 所有结构体必须声明 `@Structure.FieldOrder(...)`，并与上述字段顺序逐一对应；`size_t` 使用 `NativeLong`（或封装 `SizeT`）。
- `struct sk_sign_response` 中 `byte flags` 后 JNA 默认按 C 对齐插入 3 字节填充再放置 `int counter`，与 Clang LP64 一致。
- `struct sk_resident_key` 内的 `key` 是**内联值类型 `struct sk_enroll_response`**，而非指针；在 JNA 中应作为普通 `Structure` 字段嵌入（不可标为 `ByReference`）。
- **原生内存释放**：`sk_sign` 与 `sk_load_resident_keys` 返回的堆内存由 `ssh-keychain.dylib` 通过系统分配器分配，复制完所需 `ByteArray` / `String` 后须在 `finally` 中通过 `Native.free(Pointer.nativeValue(ptr))` 按「内层缓冲区 → 单个结构体 → 外层指针数组」顺序释放，防止内存泄漏。

### A.4 注册、读取句柄与签名流程

1. **创建密钥（`doEnroll`，不使用 `sk_enroll`）**：
   - Apple 的 `/usr/lib/ssh-keychain.dylib` 仅负责将 CryptoTokenKit（CTK）中已存在的 Secure Enclave 身份暴露给 OpenSSH，**不通过 `sk_enroll` 创建密钥**。
   - 前置校验：`request.algorithm` 必须为 `Fido2Algorithm.ECDSA_P256`（Secure Enclave 仅支持 NIST P-256）。
   - 步骤：
     1. 先调用一次 `sk_load_resident_keys(null, null, &beforeRks, &beforeCount)` 记录当前已有 `key_handle` 集合作为基线快照。
     2. 构造非空且唯一的身份标签 `<label>`（建议结合用户输入的 `userName` 与时间戳或短随机后缀，避免重名冲突），以参数数组方式调用 `ProcessBuilder` 执行：
        ```sh
        /usr/sbin/sc_auth create-ctk-identity -l <label> -k p-256-ne -t bio
        ```
        说明：`-k p-256-ne` 表示生成不可导出（non-exportable）的 Secure Enclave P-256 密钥；`-t bio` 要求使用时通过 Touch ID 认证（无 Touch ID 或合盖时 macOS 会自动提供登录密码 / Apple Watch 回退）。
     3. 若进程返回非 0，结合 stderr 判断是用户取消（映射 `Fido2Exception.Cancelled`）还是硬件/策略不可用（映射 `Fido2Exception.OperationFailed`）。
     4. 创建成功后再次调用 `sk_load_resident_keys(null, null, &afterRks, &afterCount)`，通过与基线快照的 `key_handle` 差集（并辅助比对 `user_id` / `<label>`）定位新建的 `sk_resident_key`。
     5. 校验 `public_key` 长度：若为 65 字节且首字节为 `0x04` 直接使用；若为 64 字节裸坐标 `x || y` 则补齐 `0x04` 前缀。返回 `Fido2Credential(source = Fido2Source.MAC_SECURE_ENCLAVE, ...)`。
2. **读取常驻密钥（`doListResident`）**：
   - 调用 `sk_load_resident_keys(null, null, &rks, &nrks)`。
   - 过滤 `alg == SSH_SK_ECDSA` 且符合目标 `application`（如 `"ssh:"`）的条目，将 `user_id`（UTF-8）作为默认 `label` 返回。
3. **签名（`doSign`）**：
   - 传入 `alg = SSH_SK_ECDSA`、**原始未哈希** `request.message` 与长度、`credential.application`、`credential.keyHandle`、`flags`（至少包含 `SSH_SK_USER_PRESENCE_REQD`）、`pin = null`、`options = null`。
   - 调用期间 macOS 自动弹出原生 Touch ID 认证面板（`usesSystemDialog = true`，不叠加 Swing 等待弹窗）。
   - 返回 `0` 时从 `sign_response` 读取 `sig_r`、`sig_s`、`flags` 与无符号 `counter`（`counter.toLong() and 0xffffffffL`）组装 `Fido2Assertion`；返回非 0 时映射取消或失败异常。

## B. macOS 与 Linux `libfido2`（`AbstractLibFido2Provider` / `LibFido2Bindings`）

macOS 与 Linux 访问外置 USB / NFC 安全密钥共享一套 `libfido2` 协议流，差异仅在于动态库定位、OS 门禁与权限错误映射，由子类 `MacLibFido2Provider` / `LinuxLibFido2Provider` 通过钩子提供。

### B.1 常量、枚举与初始化

```c
/* COSE 算法常量 (<fido/param.h>) */
#define COSE_ES256   -7
#define COSE_EDDSA   -8

/* fido_opt_t 枚举 (<fido/types.h>)，注意并非 0/1 布尔值 */
typedef enum {
    FIDO_OPT_OMIT  = 0,
    FIDO_OPT_FALSE = 1,
    FIDO_OPT_TRUE  = 2
} fido_opt_t;

/* 关键错误码 (<fido/err.h>) */
#define FIDO_OK                      0x00
#define FIDO_ERR_CREDENTIAL_EXCLUDED 0x19
#define FIDO_ERR_KEY_STORE_FULL      0x28
#define FIDO_ERR_KEEPALIVE_CANCEL    0x2d
#define FIDO_ERR_NO_CREDENTIALS      0x2e
#define FIDO_ERR_PIN_INVALID         0x31
#define FIDO_ERR_PIN_BLOCKED         0x32
#define FIDO_ERR_PIN_AUTH_BLOCKED    0x34
#define FIDO_ERR_PIN_REQUIRED        0x36
#define FIDO_ERR_UP_REQUIRED         0x3b
```

- 动态库加载成功后调用一次 `fido_init(0)`（仅开发排查时可改为 `FIDO_DEBUG = 0x01`，生产务必为 `0`）。
- **JNA 释放函数契约**：`libfido2` 的所有 `fido_*_free`（`fido_dev_info_free`、`fido_dev_free`、`fido_cred_free`、`fido_assert_free`、`fido_credman_rp_free`、`fido_credman_rk_free`）均接收**二级指针**（`T **`），在 JNA 中必须映射为 `PointerByReference` 并在调用前包装指针，切勿直接传裸 `Pointer` 导致原生崩溃。

### B.2 设备发现、打开与取消

1. **枚举设备**：
   - `fido_dev_info_t *devlist = fido_dev_info_new(64)`
   - `int rc = fido_dev_info_manifest(devlist, 64, &ndevs)`
   - 遍历 `i in 0 until ndevs`，取 `entry = fido_dev_info_ptr(devlist, i)`，读取 `fido_dev_info_path(entry)`、`fido_dev_info_manufacturer_string(entry)`、`fido_dev_info_product_string(entry)`、`fido_dev_info_vendor(entry)`、`fido_dev_info_product(entry)` 构建 `Fido2DeviceInfo`。
   - `finally` 中调用 `fido_dev_info_free(&devlist, 64)`（第二参数必须传入 `fido_dev_info_new` 时的原始分配容量 `64`，而非 `ndevs`）。
2. **多设备选择**：
   - 0 个设备：先由平台子类检查是否因权限受阻导致枚举失败/为空（见 C 节），否则抛 `Fido2Exception.DeviceNotFound`。
   - 1 个设备：直接使用。
   - 多个设备：调用 `interaction.selectDevice(devices)`；返回 `null` 抛 `Fido2Exception.Cancelled`。
3. **打开设备与注册取消回调**：
   - `fido_dev_t *dev = fido_dev_new()`
   - `int rc = fido_dev_open(dev, path)`；若 `rc != FIDO_OK`，先检查是否属于平台权限拒绝（macOS `kIOReturnNotPermitted` / Linux `EACCES`，可通过在子类新增 `mapOpenError(rc, path)` 钩子结合已有的 `buildPermissionGuide()` 抛出 `Fido2Exception.PermissionDenied`），否则抛 `Fido2Exception.OperationFailed`。
   - 立即通过 `cancelContext.registerCancelHandler { bindings.fido_dev_cancel(dev) }` 注册取消钩子（外层 `AbstractFido2Provider.runWithWaiting` 已统一调用 `interaction.onWaiting` / `onWaitingDone`，**切勿在子类中重复调用 `interaction.onWaiting`**）。用户在 Swing 等待窗点「取消」或关闭终端标签页时，后台调用 `fido_dev_cancel(dev)` 立即唤醒阻塞的 `make_cred` / `get_assert`（返回 `FIDO_ERR_KEEPALIVE_CANCEL`），统一映射为 `Fido2Exception.Cancelled`。
   - 操作结束后在 `finally` 中顺序执行 `fido_dev_close(dev)` 与 `fido_dev_free(&dev)`。

### B.3 注册凭据（`doEnroll` → `fido_dev_make_cred`）

按以下顺序配置 `fido_cred_t`：

```c
fido_cred_t *cred = fido_cred_new();
fido_cred_set_type(cred, coseAlg); /* COSE_EDDSA (-8) 或 COSE_ES256 (-7) */
fido_cred_set_rp(cred, application, NULL); /* 例如 "ssh:" */
fido_cred_set_user(cred, userId, userIdLen, userName, NULL, NULL);
/* 务必使用 fido_cred_set_clientdata，切勿使用 _hash！传入 32B 随机 challenge */
fido_cred_set_clientdata(cred, challenge, challengeLen);
/* 非常驻时传 FIDO_OPT_OMIT 兼容不支持显式 rk=false 的旧固件 */
fido_cred_set_rk(cred, residentKey ? FIDO_OPT_TRUE : FIDO_OPT_OMIT);
fido_cred_set_uv(cred, requireUv ? FIDO_OPT_TRUE : FIDO_OPT_OMIT);

int rc = fido_dev_make_cred(dev, cred, pin); /* 包裹在 B.6 PIN 重试循环中 */
```

结果提取与关键坑点：

- `keyHandle`：`fido_cred_id_ptr(cred)` / `fido_cred_id_len(cred)`。
- `publicKeyRaw`：`fido_cred_pubkey_ptr(cred)` / `fido_cred_pubkey_len(cred)`：
  - **`COSE_EDDSA (-8)`**：返回 **32 字节**原始公钥，直接使用。
  - **`COSE_ES256 (-7)`**：**`libfido2` 返回的是 64 字节裸坐标 `x[32] || y[32]`（不含 `0x04`）**，必须手动前置 `0x04` 拼为 **65 字节 SEC1 未压缩点 `0x04 || x[32] || y[32]`**，才能与 `WinWebAuthnProvider` 及 `app.termora.ssh.sk` 保持一致。
- `finally` 中调用 `fido_cred_free(&cred)`。

### B.4 签名断言（`doSign` → `fido_dev_get_assert`）

按以下顺序配置 `fido_assert_t`：

```c
fido_assert_t *assert = fido_assert_new();
fido_assert_set_rp(assert, credential.application);
/* 关键：务必使用 fido_assert_set_clientdata 而非 fido_assert_set_clientdata_hash！
   request.message 为原始未哈希 SSH 消息，由 libfido2 单次计算 SHA-256 */
fido_assert_set_clientdata(assert, message, messageLen);
fido_assert_allow_cred(assert, keyHandle, keyHandleLen);
/* 支持 no-touch-required：按 credential.flags 的 USER_PRESENCE 位设置 UP */
fido_assert_set_up(assert, upRequired ? FIDO_OPT_TRUE : FIDO_OPT_FALSE);
fido_assert_set_uv(assert, uvRequired ? FIDO_OPT_TRUE : FIDO_OPT_OMIT);

int rc = fido_dev_get_assert(dev, assert, pin); /* 包裹在 B.6 PIN 重试循环中 */
```

断言读取与签名格式转换（校验 `fido_assert_count(assert) >= 1`，取索引 `0`）：

- `flags`：`fido_assert_flags(assert, 0)`。
- `counter`：`fido_assert_sigcount(assert, 0).toLong() and 0xffffffffL`。
- `sig`：`fido_assert_sig_ptr(assert, 0)` / `fido_assert_sig_len(assert, 0)`：
  - **`COSE_EDDSA`（Ed25519）**：`fido_assert_sig_ptr` 直接返回 **64 字节原始签名**，无需 DER 解码。
  - **`COSE_ES256`（ECDSA P-256）**：`fido_assert_sig_ptr` 返回 **ASN.1 DER 编码的 `ECDSA-Sig-Value`**（通常 70~72 字节），复用已有 DER ECDSA 解析逻辑提取 `r` 与 `s` 后封装进 `Fido2Assertion`。
- `finally` 中调用 `fido_assert_free(&assert)`。

### B.5 读取常驻密钥（`doListResident` → `fido_credman_*`）

对应 `ssh-keygen -K`，CTAP2 Credential Management 通常强制要求 PIN 验证：

1. 分配 `rp = fido_credman_rp_new()`，在 PIN 重试循环中调用 `fido_credman_get_dev_rp(dev, rp, pin)`。
2. 遍历 `i in 0 until fido_credman_rp_count(rp)` 读取 `rpId = fido_credman_rp_id(rp, i)`；按目标 `application` 过滤（传入 `"ssh:"` 时匹配 `"ssh:"` 或以 `"ssh:"` 开头的 RP ID）。
3. 对每个匹配的 `rpId` 分配 `rk = fido_credman_rk_new()`，调用 `fido_credman_get_dev_rk(dev, rpId, rk, pin)`。
4. 遍历 `j in 0 until fido_credman_rk_count(rk)`：
   - 获取借用指针 `cred = fido_credman_rk(rk, j)`（**严禁对借用指针调用 `fido_cred_free`**）。
   - 根据 `fido_cred_type(cred)` 仅保留 `COSE_EDDSA` 与 `COSE_ES256`，读取 `fido_cred_id_ptr/len`、`fido_cred_pubkey_ptr/len`（同样注意 ES256 64B 补 `0x04` 变为 65B）以及 `fido_cred_user_name(cred)` 作为展示标签。
5. `finally` 中分别释放 `fido_credman_rk_free(&rk)` 与 `fido_credman_rp_free(&rp)`。

### B.6 PIN 重试循环与错误映射

所有可能要求 PIN 的操作（`make_cred`、`get_assert`、`credman_get_dev_rp`）统一套用如下循环：

1. 首轮传 `pin = null`（免 PIN 凭据可直接通过，不打扰用户）。
2. 当返回 `FIDO_ERR_PIN_REQUIRED`（`0x36`）或 `FIDO_ERR_PIN_INVALID`（`0x31`）时：
   - 调用 `fido_dev_get_retry_count(dev, &retries)` 查询剩余尝试次数（查询失败时传 `null`）。
   - 调用 `interaction.requestPin(retriesRemaining)` 请求用户输入 PIN；用户取消（返回 `null`）立即抛 `Fido2Exception.Cancelled`。
   - 将 `CharArray` 临时编码为 UTF-8 C 字符串后重新执行操作，并在 `finally` 中立即清零 `CharArray` 与临时字节缓冲区。
3. 不可重试错误映射：
   - `FIDO_ERR_KEEPALIVE_CANCEL`（`0x2d`）→ `Fido2Exception.Cancelled`
   - `FIDO_ERR_PIN_BLOCKED`（`0x32`）→ `Fido2Exception.PinInvalid`（提示设备 PIN 已锁死，需通过厂商工具重置 FIDO2 模块）
   - `FIDO_ERR_PIN_AUTH_BLOCKED`（`0x34`）→ `Fido2Exception.PinInvalid`（提示临时锁定，需重新插拔安全密钥）
   - `FIDO_ERR_NO_CREDENTIALS`（`0x2e`）→ `Fido2Exception.OperationFailed`（提示当前插入的安全密钥不包含该密钥句柄）
   - 其他错误 → 使用 `fido_strerr(rc)` 拼接详细诊断信息抛出 `Fido2Exception.OperationFailed`。

## C. 平台打包、Entitlements 与系统权限

### C.1 macOS：`libfido2.dylib` 构建打包、签名公证与 TCC 权限

#### 1. 原生库构建与自包含打包（复用 FreeRDP 模式）

参考仓库已有的 [`scripts/build-freerdp-macos.sh`](../../scripts/build-freerdp-macos.sh) 与 [macOS 内置 FreeRDP 客户端构建](freerdp-macos.md) 规范，新增独立构建脚本（如 `scripts/build-libfido2-macos.sh`）与 Gradle 任务 `:buildLibFido2Macos`：

- **依赖链**：`libfido2` 依赖 `libcbor` 与 `libcrypto`（OpenSSL 3）。构建时可安装 Homebrew 依赖（`brew install cmake ninja pkgconf libcbor openssl@3`），并固定 `libfido2` 官方源码 tarball 版本与 SHA-256 校验值。
- **架构策略**：与 FreeRDP 一致，默认按当前 macOS runner 架构编译单架构（`arm64` 或 `x86_64`）；如需单包兼容双架构，可在两架构产物就绪后用 `lipo -create` 合并为 Universal Mach-O。
- **推荐 CMake 参数**：

```sh
cmake -S "$source_dir" -B "$cmake_dir" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_OSX_ARCHITECTURES="$target_arch" \
    -DCMAKE_INSTALL_PREFIX="$install_dir" \
    -DCMAKE_PREFIX_PATH="$(brew --prefix libcbor);$(brew --prefix openssl@3)" \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-headerpad_max_install_names" \
    -DBUILD_SHARED_LIBS=ON \
    -DBUILD_STATIC_LIBS=OFF \
    -DBUILD_EXAMPLES=OFF \
    -DBUILD_MANPAGES=OFF \
    -DBUILD_TOOLS=OFF \
    -DNFC_LINUX=OFF
```

- **路径重写与校验**：将 `libfido2*.dylib`、`libcbor*.dylib`、`libcrypto*.dylib` 收集到 `build/fido2/macos/`，使用 `install_name_tool -id @loader_path/<name>` 与 `-change <abs> @loader_path/<dep>` 把所有非 `/usr/lib`、`/System/Library` 引用改写为相对 `@loader_path` 并移除构建期 RPATH；用 `otool -L` 断言无 `/opt/homebrew` 或 `/usr/local` 路径残留。
- **许可证与 `THIRDPARTY`**：在根目录 [`THIRDPARTY`](../../THIRDPARTY) 登记并随包附带以下许可声明（确保 `./gradlew :check-license` 与分发合规通过）：
  - `libfido2`：BSD-2-Clause License
  - `libcbor`：MIT License
  - `openssl`（`libcrypto`）：Apache License 2.0

#### 2. 衔接 `build.gradle.kts` 签名与公证

- 在 `build.gradle.kts` 的 `copy-dependencies` 任务中（`if (os.isMacOsX)` 分支）增加 `dependsOn(buildLibFido2Macos)` 并将产物复制到 `dylib/fido2`（与现有 `dylib/freerdp` 并列）；`run` 任务同步增加 `dependsOn(buildLibFido2Macos)` 并传入系统属性（如 `-Dtermora.fido2.lib.dir=...`）。
- `copy-dependencies` 末尾已自动遍历 `build/libs/dylib` 并通过 `isMachO` 对所有 `.dylib` 优先执行 `signMacOSLocalFile`（`codesign -s <id> --timestamp --force --options runtime`），`packOnMac` 也已覆盖 `.dmg` 与 `.zip` 的 `notarytool` 公证及 `stapler` 盖章，因此只要产物进入 `build/libs/dylib/fido2/` 即可无缝复用现有签名与公证链路。
- `MacLibFido2Provider` 加载原生库时（可在 `AbstractLibFido2Provider` 补全时新增 `loadLibrary()` 钩子），建议按「系统属性 `termora.fido2.lib.dir` → 打包目录 `$APPDIR/dylib/fido2` → 开发目录 `build/fido2/macos`」顺序定位 `libfido2.dylib`。

#### 3. `Entitlements.plist` 配置

- **权限范围区分**：`MacSecureEnclaveProvider`（`/usr/lib/ssh-keychain.dylib` + `sc_auth`）**无需任何额外 Entitlement**；仅 `MacLibFido2Provider` 在 Hardened Runtime（`--options runtime`）下访问外置 USB HID 需要声明 `com.apple.security.device.usb`。
- 目前 `build.gradle.kts` 的 `jpackage` 任务尚未显式传 `--mac-entitlements`。新增 `src/main/resources/macos/Entitlements.plist` 后，在 `jpackage`（`if (os.isMacOsX)` 分支）追加 `--mac-entitlements` 指向该文件。
- **重要提醒**：显式传 `--mac-entitlements` 会替换 `jpackage` 默认 entitlements，因此必须同时保留 JDK 25 JIT 与 JNA 所需的 Hardened Runtime 豁免项：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN"
  "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>com.apple.security.cs.allow-jit</key>
    <true/>
    <key>com.apple.security.cs.allow-unsigned-executable-memory</key>
    <true/>
    <key>com.apple.security.cs.disable-executable-page-protection</key>
    <true/>
    <key>com.apple.security.cs.allow-dyld-environment-variables</key>
    <true/>
    <key>com.apple.security.cs.debugger</key>
    <true/>
    <key>com.apple.security.device.usb</key>
    <true/>
</dict>
</plist>
```

> 正式公证发布包（非本地调试）应移除 `com.apple.security.cs.debugger`，仅保留 JVM 与 USB 必需项；如使用带签名验证的随包 `.dylib`，全部经同一 Developer ID 重签名后无需添加 `disable-library-validation`。

#### 4. 处理 `kIOReturnNotPermitted` 与 Input Monitoring TCC 引导

- 在 macOS 上，`libfido2` 经 `IOHIDManager` 打开 FIDO HID 设备时若未获「输入监控（Input Monitoring）」授权，`IOHIDDeviceOpen` 会被 TCC 拒绝并返回 `kIOReturnNotPermitted`（`0xe00002e2`）。
- `MacLibFido2Provider` 捕获到打开被拒（设备已枚举可见但 `fido_dev_open` 返回失败，或底层错误指向权限拒绝）时，应结合已有的 `buildPermissionGuide()` 抛出 `Fido2Exception.PermissionDenied` 引导用户：
  1. 打开「系统设置 → 隐私与安全性 → 输入监控（Input Monitoring）」（可提供快捷按钮执行 `open "x-apple.systempreferences:com.apple.preference.security?Privacy_ListenEvent"`）。
  2. 开启 **Termora** 权限（若列表中没有，点击 `+` 手动添加 `/Applications/Termora.app`；开发态 `./gradlew :run` 时需授权启动它的终端或 IDE）。
  3. **完全退出并重新启动 Termora**（TCC 权限变更仅在新进程启动后生效）。

### C.2 Linux：`libfido2.so.1` 加载策略与 `/dev/hidraw*` `udev` 规则

#### 1. 系统 `libfido2.so.1` 优先 vs 随包分发

- **首选加载系统 `libfido2.so.1`**：不同 Linux 发行版的 glibc 与 OpenSSL 3 版本差异较大，优先加载发行版官方包提供的共享库最为稳妥：
  - Debian / Ubuntu：`sudo apt install libfido2-1`
  - Fedora / RHEL：`sudo dnf install libfido2`
  - Arch Linux：`sudo pacman -S libfido2`
- `LinuxLibFido2Provider` 加载原生库时（可在 `AbstractLibFido2Provider` 补全时新增 `loadLibrary()` 钩子），建议查找顺序：
  1. `NativeLibrary.getInstance("fido2")`（JNA 自动按 `ld.so` 规则解析 `libfido2.so.1`）。
  2. 常见多架构路径兜底：`/usr/lib/x86_64-linux-gnu/libfido2.so.1`、`/usr/lib64/libfido2.so.1`、`/usr/lib/aarch64-linux-gnu/libfido2.so.1`。
  3. 若后续决定为 AppImage / `tar.gz` 随包附带，再回退检查 `$APPDIR/dylib/fido2/libfido2.so.1`（须在低版本 glibc 容器中构建并连同 `libcbor` 一并打包，且同步登记 `THIRDPARTY`）。
- 均未找到时返回 `Fido2CapabilityStatus(available = false, reason = Fido2UnavailableReason.LIBRARY_MISSING)`，在界面给出上述安装命令。

#### 2. `/dev/hidraw*` `udev` 规则（`70-u2f.rules`）

Linux 默认仅允许 `root` 访问 `/dev/hidraw*`。主流发行版安装 `libfido2` / `fido2-tools` 时通常会自带 `udev` 规则；若缺失，需部署 `/etc/udev/rules.d/70-u2f.rules` 并赋予当前活动图形会话 `uaccess` ACL（不要提示用户以 `sudo` 启动 Termora）：

```udev
# 示例：Yubico 安全密钥（VID 1050）；其他厂商可安装上游 libfido2 官方 70-u2f.rules
KERNEL=="hidraw*", SUBSYSTEM=="hidraw", ATTRS{idVendor}=="1050", TAG+="uaccess"
```

部署后刷新规则并**重新插拔安全密钥**：

```sh
sudo udevadm control --reload-rules
sudo udevadm trigger
getfacl /dev/hidraw*
```

#### 3. 处理 `EACCES`

- `LinuxLibFido2Provider` 在 `fido_dev_open` 失败且 `Native.getLastError() == 13`（`EACCES`），或 `fido_dev_info_manifest` 返回 0 个设备但 `/dev/hidraw*` 下存在节点不可读写时，应抛出 `Fido2Exception.PermissionDenied`，在 `Fido2PermissionGuide` 中展示缺失 `udev` `TAG+="uaccess"` 规则的诊断结论与上述配置命令。

## D. 真机硬件验收清单

验收目标服务端可直接使用仓库内置 Testcontainers 镜像定义（`src/test/resources/sshd/alpine-openssh-9.6` 与 `alpine-openssh-10.6`）或真实 OpenSSH 9.6 / 10.6 主机，确保服务端允许 `sk-ssh-ed25519@openssh.com` 与 `sk-ecdsa-sha2-nistp256@openssh.com` 公钥认证。

### D.1 macOS >= 26 Secure Enclave（Touch ID）验收

- [ ] **门禁与自检**：在 macOS >= 26 打开「设置 → SSH」，确认 `MAC_SECURE_ENCLAVE` 显示可用且 `apiDetail` 正确报告 `sk_api_version`（主版本 `0x000a0000`）；（如有旧版 macOS 环境）验证低于 26 时被门禁拦截为 `OS_VERSION_TOO_LOW`。
- [ ] **算法限制**：在密钥管理器选择 `MAC_SECURE_ENCLAVE` 来源时，仅允许生成 `ECDSA-SK`，`ED25519-SK` 不可选。
- [ ] **创建与读取常驻密钥**：生成新的 `ECDSA-SK` 成功唤起 Touch ID 并在密钥管理器落盘；点击「读取常驻密钥（`-K`）」可发现并导入手工通过 `sc_auth create-ctk-identity` 创建的 CTK 身份。
- [ ] **双版本 OpenSSH 登录**：使用 `ssh-copy-id` 分发公钥至 OpenSSH 9.6 与 10.6 服务端，主机选择「Public Key」连接成功；终端打印 `[SSH] 正在等待安全密钥验证…`，仅弹出系统 Touch ID 框而无多余 Swing 弹窗。
- [ ] **取消与异常恢复**：在 Touch ID 弹窗点击取消，连接立即干净中止，重试连接无需重启 Termora。
- [ ] **跨设备拦截**：将生成的 `MAC_SECURE_ENCLAVE` 密钥导入/同步至 Windows 或 Linux 尝试连接，确认抛出 `CapabilityUnavailable` 并清晰提示无法跨设备使用。

### D.2 macOS >= 26 外置安全密钥（YubiKey + `libfido2.dylib`）验收

- [ ] **打包自包含与签名公证**：`otool -L` 确认 `dylib/fido2/*.dylib` 无 `/opt/homebrew` 或 `/usr/local` 依赖；在无 Homebrew 的干净 macOS 上可正常加载；`codesign --verify --deep --strict` 与公证检查通过。
- [ ] **Input Monitoring TCC 流**：未授权「输入监控」时触发 `PermissionDenied` 与系统设置指引；授权并重启 Termora 后恢复可用。
- [ ] **全选项生成与导入导出**：分别测试 `ED25519-SK` 与 `ECDSA-SK` 的默认密钥、常驻密钥（Resident）、`verify-required`（UV）与 `no-touch-required`；与系统 `ssh-keygen -t ed25519-sk` / `ecdsa-sk` 生成的文件双向导入导出一致。
- [ ] **读取常驻密钥（`-K`）与 PIN 重试**：插入带 PIN 的 YubiKey，故意输入 1 次错误 PIN 后确认弹窗准确展示 `fido_dev_get_retry_count` 剩余次数，随后输入正确 PIN 成功列出并导入 `ssh:` 常驻密钥。
- [ ] **签名取消与多设备选择**：等待触摸时在 Swing 弹窗点击取消，硬件闪烁立即停止（`fido_dev_cancel`）且连接干净中止；同时插入两把安全密钥时正确弹出设备选择框。
- [ ] **双版本 OpenSSH 登录**：使用 `ED25519-SK` 与 `ECDSA-SK` 直连 OpenSSH 9.6 与 10.6 服务端均认证成功。

### D.3 Linux 外置安全密钥（YubiKey + `libfido2.so.1`）验收

- [ ] **依赖与权限诊断**：未安装 `libfido2` 时「设置 → SSH」显示 `LIBRARY_MISSING` 且普通 SSH 正常；移除 `70-u2f.rules` 并重插后打开设备抛出 `PermissionDenied` 并展示 `udev` 规则指引；恢复规则并重插后立即可用。
- [ ] **全功能流**：`ED25519-SK` / `ECDSA-SK` 生成、导入、`ssh-copy-id`、读取常驻密钥（`-K`）、PIN 重试、取消等待（`fido_dev_cancel`）与 `no-touch-required` 全部通过。
- [ ] **双版本 OpenSSH 登录**：分别以 `ED25519-SK` 与 `ECDSA-SK` 连接 OpenSSH 9.6 与 10.6 服务端验证通过。

### D.4 全平台 SSH Agent `sk-*` 回归验收

- [ ] 将 `id_ed25519_sk` / `id_ecdsa_sk` 加载至本机 `ssh-agent`（macOS 额外覆盖 `ssh-add -K -S /usr/lib/ssh-keychain.dylib`），在 Termora 主机选用「SSH Agent」认证分别连接 OpenSSH 9.6 与 10.6 服务端，确认终端输出 `[SSH] 正在等待 SSH Agent 签名`，触摸或通过 Touch ID 后认证成功。
