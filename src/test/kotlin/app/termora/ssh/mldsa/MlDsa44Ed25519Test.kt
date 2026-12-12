package app.termora.ssh.mldsa

import app.termora.Authentication
import app.termora.Host
import app.termora.keymgr.OhKeyPair
import app.termora.keymgr.OhKeyPairKeyPairProvider
import app.termora.plugin.internal.ssh.SshClients
import app.termora.ssh.SshExtensions
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyRandomArt
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.keyprovider.FileKeyPairProvider
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory
import org.bouncycastle.jcajce.CompositePrivateKey
import org.bouncycastle.jcajce.CompositePublicKey
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec
import org.bouncycastle.jcajce.spec.MLDSAPrivateKeySpec
import org.bouncycastle.jcajce.spec.MLDSAPublicKeySpec
import org.bouncycastle.jcajce.spec.RawEncodedKeySpec
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Security
import java.security.Signature
import java.security.SignatureException
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MlDsa44Ed25519Test {

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 验证 64 字节双种子能正确派生 1344 字节公钥、统一返回 `ssh-mldsa44-ed25519` 算法名并识别 512 位数。
     * 同时核验公钥参数缓存复用、非法长度构造拦截，以及调用 `destroy()` 后私钥进入销毁状态。
     */
    @Test
    @DisplayName("密钥生命周期-生成派生、长度校验与私钥销毁")
    fun testKeygenDerivationAndDestroy() {
        val kp = MlDsa44Ed25519.generateKeyPair()
        val pub = assertIsMlDsaPublicKey(kp.public)
        val priv = assertIsMlDsaPrivateKey(kp.private)

        assertEquals(MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE, pub.rawBytes().size)
        assertEquals(MlDsa44Ed25519.COMPOSITE_PRIVATE_KEY_SIZE, priv.rawBytes().size)
        assertEquals(pub, priv.derivePublicKey())
        assertEquals(MlDsa44Ed25519.KEY_TYPE, pub.keyType)
        assertEquals(MlDsa44Ed25519.KEY_TYPE, pub.algorithm)
        assertEquals(MlDsa44Ed25519.KEY_TYPE, priv.algorithm)
        assertSame(pub.mldsaPublicKey(), pub.mldsaPublicKey())
        assertSame(pub.ed25519PublicKey(), pub.ed25519PublicKey())
        assertEquals(MlDsa44Ed25519.KEY_TYPE, KeyUtils.getKeyType(pub))
        assertEquals(MlDsa44Ed25519.KEY_TYPE, KeyUtils.getKeyType(priv))
        assertEquals(MlDsa44Ed25519.KEY_SIZE_BITS, KeyUtils.getKeySize(pub))
        assertEquals(MlDsa44Ed25519.KEY_SIZE_BITS, KeyUtils.getKeySize(priv))

        assertFailsWith<IllegalArgumentException> {
            MlDsa44Ed25519PublicKey(ByteArray(MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE - 1))
        }
        assertFailsWith<IllegalArgumentException> {
            MlDsa44Ed25519PrivateKey(ByteArray(MlDsa44Ed25519.COMPOSITE_PRIVATE_KEY_SIZE - 1))
        }

        val clonePriv = MlDsa44Ed25519PrivateKey(priv.rawBytes())
        assertEquals(priv, clonePriv)
        priv.destroy()
        assertTrue(priv.isDestroyed)
        assertFailsWith<IllegalStateException> { priv.rawBytes() }
        assertFalse(priv == clonePriv)
    }

    /**
     * 验证私钥销毁后禁止再通过任何读取接口获取敏感种子材料或继续派生公钥。
     * 先确认销毁前 `mldsaSeed()` 与 `ed25519Seed()` 分别对应前 32 与后 32 字节，再检查销毁后全部抛出 `IllegalStateException`。
     */
    @Test
    @DisplayName("密钥销毁-销毁后禁止读取双种子与派生公钥")
    fun testDestroyedPrivateKeyRejectsSeedAccess() {
        val kp = MlDsa44Ed25519.generateKeyPair()
        val priv = assertIsMlDsaPrivateKey(kp.private)

        val full = priv.rawBytes()
        val mldsa = priv.mldsaSeed()
        val ed25519 = priv.ed25519Seed()
        assertEquals(MlDsa44Ed25519.MLDSA44_SEED_SIZE, mldsa.size)
        assertEquals(MlDsa44Ed25519.ED25519_SEED_SIZE, ed25519.size)
        assertContentEquals(full, mldsa + ed25519)
        full.fill(0)
        mldsa.fill(0)
        ed25519.fill(0)

        priv.destroy()
        assertTrue(priv.isDestroyed)
        assertFailsWith<IllegalStateException> { priv.rawBytes() }
        assertFailsWith<IllegalStateException> { priv.mldsaSeed() }
        assertFailsWith<IllegalStateException> { priv.ed25519Seed() }
        assertFailsWith<IllegalStateException> { priv.encoded }
        assertFailsWith<IllegalStateException> { priv.derivePublicKey() }
    }

    /**
     * 验证复合签名在预哈希原语层和 MINA `Signature` 接口层均满足 ML-DSA-44 与 Ed25519 双分量必须同时通过的要求。
     * 分别翻转两分量各 1 bit、修改摘要、替换公钥、传入错误长度、篡改 wire 算法名及追加尾字节，确认均被拒绝。
     */
    @Test
    @DisplayName("签名原语-双分量签名验签与各类篡改拒绝")
    fun testSignVerifyAndTamperRejection() {
        val kp = MlDsa44Ed25519.generateKeyPair()
        val otherKp = MlDsa44Ed25519.generateKeyPair()
        val pub = assertIsMlDsaPublicKey(kp.public)
        val priv = assertIsMlDsaPrivateKey(kp.private)
        val message = "termora ssh-mldsa44-ed25519 payload".toByteArray(StandardCharsets.UTF_8)
        val digest = sha512(message)

        val rawSig = MlDsa44Ed25519Crypto.signPreHashed(priv, digest)
        assertEquals(MlDsa44Ed25519.COMPOSITE_SIGNATURE_SIZE, rawSig.size)
        assertTrue(MlDsa44Ed25519Crypto.verifyPreHashed(pub, digest, rawSig))

        // 翻转 ML-DSA-44 签名分量中的 1 bit
        val mldsaTampered = rawSig.copyOf()
        mldsaTampered[0] = (mldsaTampered[0].toInt() xor 0x01).toByte()
        assertFalse(MlDsa44Ed25519Crypto.verifyPreHashed(pub, digest, mldsaTampered))

        // 翻转 Ed25519 签名分量中的 1 bit
        val edTampered = rawSig.copyOf()
        edTampered[MlDsa44Ed25519.MLDSA44_SIGNATURE_SIZE] =
            (edTampered[MlDsa44Ed25519.MLDSA44_SIGNATURE_SIZE].toInt() xor 0x01).toByte()
        assertFalse(MlDsa44Ed25519Crypto.verifyPreHashed(pub, digest, edTampered))

        // 篡改消息摘要与替换公钥
        assertFalse(MlDsa44Ed25519Crypto.verifyPreHashed(pub, sha512("other".toByteArray(StandardCharsets.UTF_8)), rawSig))
        assertFalse(MlDsa44Ed25519Crypto.verifyPreHashed(assertIsMlDsaPublicKey(otherKp.public), digest, rawSig))
        assertFalse(MlDsa44Ed25519Crypto.verifyPreHashed(pub, digest, ByteArray(rawSig.size - 1)))

        // MINA SSHD Signature 接口（兼容裸签名与 SSH wire 封包格式）
        val factory = MlDsa44Ed25519SignatureFactory
        val signer = factory.create()
        signer.initSigner(null, priv)
        signer.update(null, message)
        val sshSig = signer.sign(null)
        assertEquals(MlDsa44Ed25519.COMPOSITE_SIGNATURE_SIZE, sshSig.size)

        val verifier = factory.create()
        verifier.initVerifier(null, pub)
        verifier.update(null, message)
        assertTrue(verifier.verify(null, sshSig))

        val wireFramed = ByteArrayBuffer().apply {
            putString(MlDsa44Ed25519.KEY_TYPE)
            putBytes(sshSig)
        }.compactData
        verifier.initVerifier(null, pub)
        verifier.update(null, message)
        assertTrue(verifier.verify(null, wireFramed))

        // 错误的 wire 算法名
        val wrongAlgoWire = ByteArrayBuffer().apply {
            putString("ssh-ed25519")
            putBytes(sshSig)
        }.compactData
        verifier.initVerifier(null, pub)
        verifier.update(null, message)
        assertFailsWith<SignatureException> { verifier.verify(null, wrongAlgoWire) }

        // wire 封包末尾附带多余字节
        val trailingWire = wireFramed + byteArrayOf(0x00)
        verifier.initVerifier(null, pub)
        verifier.update(null, message)
        assertFailsWith<SignatureException> { verifier.verify(null, trailingWire) }

        // wire 封包内的原始签名长度异常
        val badLenWire = ByteArrayBuffer().apply {
            putString(MlDsa44Ed25519.KEY_TYPE)
            putBytes(ByteArray(16))
        }.compactData
        verifier.initVerifier(null, pub)
        verifier.update(null, message)
        assertFailsWith<SignatureException> { verifier.verify(null, badLenWire) }

        // 既非 2484 字节裸签名也非合法 wire 封包的截断数据
        verifier.initVerifier(null, pub)
        verifier.update(null, message)
        assertFailsWith<SignatureException> { verifier.verify(null, byteArrayOf(1, 2, 3)) }
    }

    /**
     * 对照 OpenSSH 10.6p2 `draft-ietf-lamps-pq-composite-sigs.json` 官方 KAT 向量核验实现兼容性。
     * 加载固定向量 `(m, pk, sk, s)` 验证种子展开公钥与空上下文签名均完全一致，并确认任一分量翻转 1 bit 即验签失败。
     */
    @Test
    @DisplayName("标准向量-OpenSSH 10.6p2 官方复合签名 KAT 一致性")
    fun testOfficialOpenSshKatVector() {
        val decoder = Base64.getDecoder()
        val m = decoder.decode(OPENSSH_KAT_M_B64)
        val pk = decoder.decode(OPENSSH_KAT_PK_B64)
        val sk = decoder.decode(OPENSSH_KAT_SK_B64)
        val s = decoder.decode(OPENSSH_KAT_S_B64)
        val digest = sha512(m)

        val priv = MlDsa44Ed25519PrivateKey(sk)
        assertContentEquals(pk, priv.derivePublicKey().rawBytes())

        val pub = MlDsa44Ed25519PublicKey(pk)
        assertTrue(MlDsa44Ed25519Crypto.verifyPreHashed(pub, digest, s))

        val sFlipMldsa = s.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        assertFalse(MlDsa44Ed25519Crypto.verifyPreHashed(pub, digest, sFlipMldsa))

        val sFlipEd = s.copyOf().apply {
            this[MlDsa44Ed25519.MLDSA44_SIGNATURE_SIZE] =
                (this[MlDsa44Ed25519.MLDSA44_SIGNATURE_SIZE].toInt() xor 0x01).toByte()
        }
        assertFalse(MlDsa44Ed25519Crypto.verifyPreHashed(pub, digest, sFlipEd))
    }

    /**
     * 验证 `openssh-key-v1` 解析、bcrypt KDF 解密、`.pub` 编码和 SHA-256 指纹计算与真 `ssh-keygen` 输出一致。
     * 用 OpenSSH `V_10_6_P2` 官方样本 `mldsa44_ed25519_1`（明文）与 `_pw`（加密）经 `FileKeyPairProvider` 解码核对，并验证错口令解密失败。
     */
    @Test
    @DisplayName("文件互通-加载 OpenSSH 10.6p2 官方明文与口令加密密钥")
    fun testOfficialOpenSshKeyFilesInterop(@TempDir tempDir: Path) {
        val plainFile = tempDir.resolve("mldsa44_ed25519_1")
        val pwFile = tempDir.resolve("mldsa44_ed25519_1_pw")
        Files.writeString(plainFile, OPENSSH_KEY_1_PLAIN, StandardCharsets.UTF_8)
        Files.writeString(pwFile, OPENSSH_KEY_1_PW, StandardCharsets.UTF_8)

        val plainPairs = FileKeyPairProvider(plainFile).loadKeys(null).toList()
        assertEquals(1, plainPairs.size)
        val plainKp = plainPairs.first()

        val pwProvider = FileKeyPairProvider(pwFile).apply {
            passwordFinder = FilePasswordProvider.of("mekmitasdigoat")
        }
        val pwPairs = pwProvider.loadKeys(null).toList()
        assertEquals(1, pwPairs.size)
        val pwKp = pwPairs.first()

        assertIsMlDsaPublicKey(plainKp.public)
        assertIsMlDsaPrivateKey(plainKp.private)
        assertIsMlDsaPublicKey(pwKp.public)
        assertIsMlDsaPrivateKey(pwKp.private)
        assertEquals(plainKp.public, pwKp.public)
        assertEquals(plainKp.private, pwKp.private)

        val entry = PublicKeyEntry.parsePublicKeyEntry(OPENSSH_KEY_1_PUB)
        val resolvedPub = entry.resolvePublicKey(null, null, PublicKeyEntryResolver.FAILING)
        assertTrue(KeyUtils.compareKeys(plainKp.public, resolvedPub))

        assertEquals(OPENSSH_KEY_1_FP, KeyUtils.getFingerPrint(plainKp.public))
        assertEquals(MlDsa44Ed25519.KEY_TYPE, KeyUtils.getKeyType(plainKp.public))
        assertEquals(MlDsa44Ed25519.KEY_TYPE, KeyUtils.getKeyType(plainKp.private))
        assertEquals(MlDsa44Ed25519.KEY_SIZE_BITS, KeyUtils.getKeySize(plainKp.public))
        assertEquals(MlDsa44Ed25519.KEY_SIZE_BITS, KeyUtils.getKeySize(plainKp.private))

        val baos = ByteArrayOutputStream()
        OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(plainKp.public, "MLDSA44-ED25519 test key #1", baos)
        assertEquals(OPENSSH_KEY_1_PUB, baos.toString(StandardCharsets.UTF_8).trim())

        assertFailsWith<Exception> {
            val loaded = pwFile.let { path ->
                Files.newInputStream(path).use { input ->
                    OpenSSHKeyPairResourceParser.INSTANCE.loadKeyPairs(
                        null,
                        null,
                        FilePasswordProvider.of("wrong-passphrase"),
                        input
                    ).toList()
                }
            }
            assertTrue(loaded.isEmpty(), "Expected wrong passphrase to fail rather than return keys")
        }
    }

    /**
     * 借助独立的 Bouncy Castle 1.87 JCA 实现做交叉验签，防止域分离前缀或 SHA-512 拼接出错时出现“自签自验闭环掩盖”。
     * 将同一对种子组装为 JCA `CompositePublicKey`/`CompositePrivateKey`，测试双方 `MLDSA44-Ed25519-SHA512` 相互签名验签。
     */
    @Test
    @DisplayName("交叉验签-与 BouncyCastle 1.87 JCA 复合签名双向互通")
    fun testBouncyCastleJcaCrossVerification() {
        assertTrue(SecurityUtils.isBouncyCastleRegistered())
        val bcProvider = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
            ?: BouncyCastleProvider().also { Security.addProvider(it) }

        val kp = MlDsa44Ed25519.generateKeyPair()
        val pub = assertIsMlDsaPublicKey(kp.public)
        val priv = assertIsMlDsaPrivateKey(kp.private)
        val mldsaSeed = priv.mldsaSeed()
        val edSeed = priv.ed25519Seed()

        val bcCompositePub: CompositePublicKey
        val bcCompositePriv: CompositePrivateKey
        try {
            val mldsaKf = KeyFactory.getInstance("ML-DSA-44", bcProvider)
            val edKf = KeyFactory.getInstance("Ed25519", bcProvider)
            val bcMldsaPub = mldsaKf.generatePublic(
                MLDSAPublicKeySpec(MLDSAParameterSpec.ml_dsa_44, pub.mldsaPublicKey().encoded)
            )
            val bcEdPub = edKf.generatePublic(RawEncodedKeySpec(pub.ed25519PublicKey().encoded))
            bcCompositePub = CompositePublicKey.builder("MLDSA44-Ed25519-SHA512")
                .addPublicKey(bcMldsaPub)
                .addPublicKey(bcEdPub)
                .build()

            val bcMldsaPriv = mldsaKf.generatePrivate(
                MLDSAPrivateKeySpec(MLDSAParameterSpec.ml_dsa_44, mldsaSeed)
            )
            val edPrivInfo = PrivateKeyInfoFactory.createPrivateKeyInfo(Ed25519PrivateKeyParameters(edSeed, 0))
            val bcEdPriv = edKf.generatePrivate(PKCS8EncodedKeySpec(edPrivInfo.encoded))
            bcCompositePriv = CompositePrivateKey.builder("MLDSA44-Ed25519-SHA512")
                .addPrivateKey(bcMldsaPriv)
                .addPrivateKey(bcEdPriv)
                .build()
        } finally {
            mldsaSeed.fill(0)
            edSeed.fill(0)
        }

        val payload = "cross-verify between Termora and BC 1.87 JCA".toByteArray(StandardCharsets.UTF_8)
        val payloadDigest = sha512(payload)

        // Termora 签名 -> BC JCA 验签
        val termoraSig = MlDsa44Ed25519Crypto.signPreHashed(priv, payloadDigest)
        val bcVerifier = Signature.getInstance("MLDSA44-Ed25519-SHA512", bcProvider)
        bcVerifier.initVerify(bcCompositePub)
        bcVerifier.update(payload)
        assertTrue(bcVerifier.verify(termoraSig))

        // BC JCA 签名 -> Termora 验签
        val bcSigner = Signature.getInstance("MLDSA44-Ed25519-SHA512", bcProvider)
        bcSigner.initSign(bcCompositePriv)
        bcSigner.update(payload)
        val bcSig = bcSigner.sign()
        assertTrue(MlDsa44Ed25519Crypto.verifyPreHashed(pub, payloadDigest, bcSig))
    }

    /**
     * 覆盖 `OpenSSHKeyPairResourceWriter` 写出重读及 `sshd-common` 3 个补丁类的行为与回归边界。
     * 测试明文/AES-256-CTR 私钥读写、`derivePublicKey`、`KeyRandomArt` 与 `Buffer` 公钥往返，并确保匿名未知 `PrivateKey` 不会误匹配 `SkECDSA`、篡改内嵌公钥会被拒绝。
     */
    @Test
    @DisplayName("编解码补丁-OpenSSH 读写往返与 sshd-common 扩展补丁回归")
    fun testOpenSshRoundTripAndSshdCommonPatch(@TempDir tempDir: Path) {
        val kp = MlDsa44Ed25519.generateKeyPair()

        // 明文读写往返
        val plainPath = tempDir.resolve("id_mldsa_plain")
        Files.newOutputStream(plainPath).use { out ->
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, "plain comment", null, out)
        }
        val reloadedPlain = FileKeyPairProvider(plainPath).loadKeys(null).single()
        assertEquals(kp.public, reloadedPlain.public)
        assertEquals(kp.private, reloadedPlain.private)
        assertEquals(kp.public, assertIsMlDsaPrivateKey(reloadedPlain.private).derivePublicKey())
        assertNull(KeyUtils.recoverPublicKey(reloadedPlain.private))

        // 加密读写往返
        val encPath = tempDir.resolve("id_mldsa_enc")
        val encContext = OpenSSHKeyEncryptionContext().apply {
            cipherName = OpenSSHKeyEncryptionContext.AES
            cipherType = "256"
            cipherMode = "CTR"
            password = "secret"
        }
        Files.newOutputStream(encPath).use { out ->
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, "enc comment", encContext, out)
        }
        val reloadedEnc = FileKeyPairProvider(encPath).apply {
            passwordFinder = FilePasswordProvider.of("secret")
        }.loadKeys(null).single()
        assertEquals(kp.public, reloadedEnc.public)
        assertEquals(kp.private, reloadedEnc.private)

        // KeyRandomArt 与 Buffer 公钥往返（putPublicKey/publicKey 及 putRawPublicKey/rawPublicKey）
        assertTrue(KeyRandomArt(kp.public).toString().isNotBlank())

        val pubBuf = ByteArrayBuffer().apply { putPublicKey(kp.public) }
        assertEquals(kp.public, pubBuf.publicKey)

        val rawPubBuf = ByteArrayBuffer().apply { putRawPublicKey(kp.public) }
        assertEquals(kp.public, rawPubBuf.rawPublicKey)

        // 回归：未知 PrivateKey 在 KeyUtils.getKeyType 必须返回 null（不得误匹配 SkECDSA 的 PrivateKey.class）
        val unknownPriv = object : PrivateKey {
            override fun getAlgorithm(): String = "UNKNOWN"
            override fun getFormat(): String? = null
            override fun getEncoded(): ByteArray? = null
        }
        assertNull(KeyUtils.getKeyType(unknownPriv))

        // 解码器应拒绝内嵌公钥与私钥种子派生结果不一致的私钥数据
        val priv = assertIsMlDsaPrivateKey(kp.private)
        val wrongPub = assertIsMlDsaPublicKey(MlDsa44Ed25519.generateKeyPair().public)
        val tamperedPayload = ByteArrayBuffer().apply {
            putBytes(wrongPub.rawBytes())
            putBytes(priv.rawBytes())
        }.compactData
        assertFailsWith<GeneralSecurityException> {
            MlDsa44Ed25519PrivateKeyDecoder().decodePrivateKey(
                null,
                MlDsa44Ed25519.KEY_TYPE,
                null,
                ByteArrayInputStream(tamperedPayload)
            )
        }
    }

    /**
     * 验证密钥管理器数据库模型 `OhKeyPair` 与主密码 `SshAgentSigner` 的公钥解析均已接入 `MLDSA44-ED25519`。
     * 经 `OhKeyPairKeyPairProvider.generateKeyPair` 还原密钥对后核对一致性，再对导出的 `.pub` 校验 `parsePublicKey` 与 `extractKeyBlob` 往返。
     */
    @Test
    @DisplayName("模块集成-OhKeyPair 持久化加载与 SshAgentSigner 公钥解析")
    fun testOhKeyPairProviderAndSshAgentSigner() {
        val kp = MlDsa44Ed25519.generateKeyPair()
        val encoder = Base64.getEncoder()
        val ohKeyPair = OhKeyPair(
            id = "test-mldsa-id-${System.nanoTime()}",
            publicKey = encoder.encodeToString(kp.public.encoded),
            privateKey = encoder.encodeToString(kp.private.encoded),
            type = OhKeyPair.TYPE_MLDSA44_ED25519,
            name = "mldsa-test",
            remark = "",
            length = MlDsa44Ed25519.KEY_SIZE_BITS,
            sort = 0L,
        )

        val generated = OhKeyPairKeyPairProvider.generateKeyPair(ohKeyPair)
        assertEquals(kp.public, generated.public)
        assertEquals(kp.private, generated.private)

        val baos = ByteArrayOutputStream()
        OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(kp.public, "agent-comment", baos)
        val openSshText = baos.toString(StandardCharsets.UTF_8).trim()

        val parsed = app.termora.masterpassword.SshAgentSigner.parsePublicKey(openSshText)
        assertTrue(KeyUtils.compareKeys(kp.public, parsed))

        val blob = app.termora.masterpassword.SshAgentSigner.extractKeyBlob(openSshText)
        assertEquals(kp.public, ByteArrayBuffer(blob).rawPublicKey)
    }

    /**
     * 在无容器环境下端到端验证 `SshClients` 与 MINA 协议栈的 `ssh-mldsa44-ed25519` 握手、公钥认证与 `known_hosts` 流程。
     * 启动仅开启该算法的内嵌 `SshServer`，依次测首次握手入库并执行命令、二次 `RejectAll` 严格验签，以及服务端更换密钥后的拦截拒绝。
     */
    @Test
    @DisplayName("协议联调-内嵌 MINA 服务端握手、公钥认证与 known_hosts 校验")
    fun testEmbeddedMinaServerEndToEnd(@TempDir tempDir: Path) {
        val hostKp1 = MlDsa44Ed25519.generateKeyPair()
        val hostKp2 = MlDsa44Ed25519.generateKeyPair()
        val clientKp = MlDsa44Ed25519.generateKeyPair()
        val knownHostsFile = tempDir.resolve("known_hosts")

        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(hostKp1)
            signatureFactories = listOf(MlDsa44Ed25519SignatureFactory)
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "test" && KeyUtils.compareKeys(clientKp.public, key)
            }
            commandFactory = CommandFactory { _, command ->
                object : Command {
                    private var out: OutputStream? = null
                    private var callback: ExitCallback? = null
                    override fun setInputStream(inStream: InputStream?) = Unit
                    override fun setOutputStream(out: OutputStream?) {
                        this.out = out
                    }
                    override fun setErrorStream(err: OutputStream?) = Unit
                    override fun setExitCallback(callback: ExitCallback?) {
                        this.callback = callback
                    }
                    override fun start(channel: ChannelSession?, env: Environment?) {
                        out?.write("mldsa-ok:$command".toByteArray(StandardCharsets.UTF_8))
                        out?.flush()
                        callback?.onExit(0)
                    }
                    override fun destroy(channel: ChannelSession?) = Unit
                }
            }
        }
        server.start()

        try {
            val targetHost = Host(
                name = "mldsa-e2e",
                protocol = "SSH",
                host = "127.0.0.1",
                port = server.port,
                username = "test",
                authentication = Authentication.No,
            )

            // 首次连接：接受未知主机密钥并写入 known_hosts
            val client1 = SshClients.openClient(targetHost)
            try {
                client1.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(clientKp)
                client1.serverKeyVerifier =
                    KnownHostsServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE, knownHostsFile)
                val session1 = client1.connect("test", "127.0.0.1", server.port)
                    .verify(Duration.ofSeconds(10))
                    .session
                try {
                    assertTrue(session1.auth().verify(Duration.ofSeconds(10)).isSuccess)
                    assertEquals(
                        MlDsa44Ed25519.KEY_TYPE,
                        session1.getNegotiatedKexParameter(KexProposalOption.SERVERKEYS)
                    )
                    assertTrue(KeyUtils.compareKeys(hostKp1.public, session1.serverKey))

                    val (exitCode, output) = SshClients.execChannel(session1, "ping")
                    assertEquals(0, exitCode)
                    assertEquals("mldsa-ok:ping", output)
                } finally {
                    session1.close(true)
                }
            } finally {
                client1.close()
            }

            assertTrue(Files.exists(knownHostsFile))
            val knownHostsText = Files.readString(knownHostsFile, StandardCharsets.UTF_8)
            assertTrue(MlDsa44Ed25519.KEY_TYPE in knownHostsText)

            // 二次连接：严格按 known_hosts 验签（委托 RejectAll）
            val client2 = SshClients.openClient(targetHost)
            try {
                client2.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(clientKp)
                client2.serverKeyVerifier =
                    KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, knownHostsFile)
                val session2 = client2.connect("test", "127.0.0.1", server.port)
                    .verify(Duration.ofSeconds(10))
                    .session
                try {
                    assertTrue(session2.auth().verify(Duration.ofSeconds(10)).isSuccess)
                    val (exitCode, output) = SshClients.execChannel(session2, "again")
                    assertEquals(0, exitCode)
                    assertEquals("mldsa-ok:again", output)
                } finally {
                    session2.close(true)
                }
            } finally {
                client2.close()
            }

            // 三次连接：服务端轮换主机密钥，变更后的密钥必须被拒绝
            server.keyPairProvider = KeyPairProvider.wrap(hostKp2)
            val client3 = SshClients.openClient(targetHost)
            try {
                client3.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(clientKp)
                client3.serverKeyVerifier =
                    KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, knownHostsFile)
                val session3 = client3.connect("test", "127.0.0.1", server.port)
                    .verify(Duration.ofSeconds(10))
                    .session
                try {
                    assertFailsWith<SshException> {
                        session3.auth().verify(Duration.ofSeconds(10))
                    }
                } finally {
                    session3.close(true)
                }
            } finally {
                client3.close()
            }
        } finally {
            server.stop(true)
        }
    }

    private fun sha512(message: ByteArray): ByteArray {
        return MessageDigest.getInstance("SHA-512").digest(message)
    }

    private fun assertIsMlDsaPublicKey(key: Any?): MlDsa44Ed25519PublicKey {
        assertNotNull(key)
        assertTrue(key is MlDsa44Ed25519PublicKey, "Expected MlDsa44Ed25519PublicKey but got ${key.javaClass.name}")
        return key
    }

    private fun assertIsMlDsaPrivateKey(key: Any?): MlDsa44Ed25519PrivateKey {
        assertNotNull(key)
        assertTrue(key is MlDsa44Ed25519PrivateKey, "Expected MlDsa44Ed25519PrivateKey but got ${key.javaClass.name}")
        return key
    }

    companion object {
        private val OPENSSH_KEY_1_PUB =
            "ssh-mldsa44-ed25519 AAAAE3NzaC1tbGRzYTQ0LWVkMjU1MTkAAAVA5vnf402KSS7+u01Wy0CDdPz5VPz6f5ZiaMjw//F+fA/4KTsZuNZHhYpCEsN4LHoiOfqMKVurC9OwvGSttaW8rTYQXXeibA2/r+b4aI61FRpX8fBq69l/nAfG6AHYpgTEczrEuOsfvTqqxvOCmTjcLQlUzGAmmEAKxC5hkoqThlYpPDy1mBpWKZaQhU0faGfRiuHnWDiCDnFTmRFyRmj+z60pAY6/8ruggW294qFdNrpMtYYsiWXl6mObMdvqci0USq9d6JEoI7UxGZt+a5neh0v8KPVdzd3c8rMp7ZB5MorS7QQiOS7qykYl/mFSkPmvLJBTvg7JywrdQls0EErRX1o9Unm3ocIOJ111qOaWTO3WE8S0otCpL+WVVP5m/fNzFffGlD1cRdOKMQqu69pqLcSfp3u1p//yEt7bmtu6FEpohwCHXal16uCGa6l+lLuhpgrPREGVnsuR6/btT4+3AFKP4JlxEXBofkmxIcG/3oQGyI2yY6QJTkTFCbfmaFNH7/Z8qqrmz3npdEWwSCTK8ZiZKosqGt5DmHLg73ntSS8gmoqbSCcTajwdTATn08xedyKS5yQEU2t8is4PM7xXMZeXWhmzBHouPsXY5Pe4VG+x9X9ScpczdTEZOHDBxiJsUk+MN/8hCg/VHUF7v1Z3BmTpvBJQl4Hl7rk/6N3AtYL9MQQ7q0tjXabpIYhQpe2USKZcqTkEbvSgegQmJSBXZqdHJCdJehRp6ZEGPIO0uDJJef1cUbNrB6oVcIz7Ev0VmGIUjZslXpCJylZ3QQNIZltAmprqlGJAogsVWErSCVaFKVAjWSZM3BtbNcwx/RdVOhsNr1Hx6niLQ8ZLk5dVqF8ZNeRCCh5xEkcoWGCQgD00BpJo9eP2GRTWS1ur7gcc5wmBlf2CATc+Tqms8+CkSNqQMqZ4rFYbFlK5C9cbTEJ/l+GfcaXFQ6u8KFO0pJW/XC7U4eRVJxb7EA823Bnk8SmvcWQakfguY5rZL2o9LbfCKV6tNFLMsSwWKtlg64k+zeVsbnaapR7jmP/mGYJxI0qXlhW1C0XLZwhvM3766bkjfdEqLdyu27IeyMNgXaf/0xp9UZXQwGg9Xz+c8a+EDKt5HpL8IvRlEPFkw1zipicglT3mcsmoXWLa8UZh7DQbgqCtlsrDwz9XLkqhlwsj6pF00vS8kTDqtdcd9g/3kt8d9chdGpWiA/mTx+gYS9LFG5wKW7PVYZyj1L0HN2X+Rce7O+FrJshMs4GGmezRb6G9ZY9nusdH1GMn/9S7a33U1LiBp4XMM/vhj1aYWor3BBCstaJnED6A5aSDBg5nixTeAhvyKkYlgQgRMhvwthssmjSGt1lnOszuQjeBLSKdlcXPmr0apHGtSCYai8PL7zdEnk4DK6Ul6jL+hAWs5F0J2R32j1OCCUlbS3xziOpWKGxXPrEJ0+g0aF15cKfvPzJ8zchPPC5QcjFmSgXfh/3xNzN0ktGAfoU1ko5asfAJwqd8dN6KWoLh68VDnztQg2nGQtXlrRZK/emNaeIRJbF+6pVjzCwFnFJbgXPqG1Yr0KwqOP0/guYO11QTszlNJi8WidtPa3NhB6JcXvpZUpWBYk1khEnX3KRGW5GVflOgWq4PYHG7GFUp26iaKuoUg17qx7NMSJzq/UoLOYIu3oKMzuLZqc2f8PEy7ZXaeRrg07R1EfSL4dfpZ2eKy4ldxHPfqhYKExEC8UfMLgR1YBzYpyB5OyRDMoRgxOu322bmeX6gYN3u5IrC1DIIuFSbih8v0+4KSYIfJ+TRjI18cCBC MLDSA44-ED25519 test key #1"

        private const val OPENSSH_KEY_1_FP = "SHA256:PwdCORll4fc1VZuqA0RN3k0MLS16G7vc0KffRBzIiHw"

        private val OPENSSH_KEY_1_PLAIN = """
-----BEGIN OPENSSH PRIVATE KEY-----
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
N0IGtleSAjMQEC
-----END OPENSSH PRIVATE KEY-----
""".trimIndent() + "\n"

        private val OPENSSH_KEY_1_PW = """
-----BEGIN OPENSSH PRIVATE KEY-----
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
-----END OPENSSH PRIVATE KEY-----
""".trimIndent() + "\n"

        private const val OPENSSH_KAT_M_B64 =
            "VGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4="

        private const val OPENSSH_KAT_PK_B64 =
            "FlplaQIgVuYEA04nN9VXyMWK4XDhRhnaGaWO6FqoCtiDr5rL89omEFSIf811XxbbHpKBJzROqBqKfbPgsrMRZjBdHeRn5Oi4pK7bshdjBkXm7yCqPfMC50PkzKI5CFTsw13ikA4UmJuBupSxXDzhEchHLCybpQPBdr++Tr4NKh0cEaDi9GFlDdzLsDP/1d9Dh1N57rHOCPLi/7tjmqPYrCzFspEADbBkKBfwNgPRajzMl8FnQB8qQfMzK5tiO6jKEb+fd0C5UhwOYe4NXLazpqGtsV82Z0IC1DrQvHXNvePyHT/hOASYQQKM7D8MUSs954UFZPYFqvQrh1JyRl+87cFioQGOjfn3tt2uhYpMqzyRyeaywjwq8tyJC4ZAGuTTfDqXr76QdvTB4lKX42llgyIIdBwc4DBjugWYEiVR/PxGmzwyIBSM9PgXPAW+ijfEkyqayX0cPQRFaqi6JKxhg0iWADGTssEK8ofZwz4N711co7LRNSqfcRFb+QT9v3aAQS/VZsxyTybLHLpACDsq9qDCctewHEKZpVazOFRkTZlTIsp/YBd9avMTFWIgaxRjnuKiaLpMek0Hlx9BdvSQM9b7zFlIMGw11HBBtg/R22UfK+x2zNqSZeS3ZN6fylfum2YAm7IrNzn4car8g64DfQ6AMZHePK4eql5d5n8iShRAFTRg8jGv6pkaQBM1OaPcWMba1eDicN5pyCaYgwrhYy2yVN3uTOF4/Z1pxZ8XQ3Dx6zkA79f4P7dNhjGdYnlBH1wAnwTdGeP4epk3aF3jR/JJjRx0MxevLEYKN3DrSE580KWTmGEMM9UQcPz9sJ/+VgNkgRKGRXhw001q8vAzEhriL8mFnZhBaCNvGTbckPTH4ri3qWHbiDpztzjqKg7/bmZflQ7N7y3eX8wWSZ0g0Yh9KDJqwsIc7maoD20LxQRCr2dQZJ8mNOjsr+NonCDPBA4usp9i16WU1bBwRb81p+K6MWrax+wG+m2eBn/n/tkXBYYy1r0fBfiTizFQY6bna0HSzXqHkwwmDYc20ZGo77JE4bBlagKFQ12W74bSe7HwP28DxtvWKW56Is6lMuqZVkg8GQMW4Iz3hX9SKBe6/tw06PegPDbp/RfFAxzq9vcb5FU9kshMdnvTAY6I7OjgVGR8FXN4iZARzU5+BBQa4QblkxDUyiPLSjSSAX3oKkWmu9S9LxmrhsHgd2KOqbZL19EoZrx+eQyseaLjDuF569Da6V133Nqej46CPTZNp6ojwNSAjPY2ai1D0hZ8GQpTaeTRRiVcFUps4UHRCsUbBSTC5RJLVoGqj0eORAhib4xp7DGlKf7s1j88ZH1OgOw/rIbFMsyKSQsKKmI22Bo3FW2iVL/SoPGOKDupMQJvolkieVqK0DjUxsfDLf/VpkrM6fH3FIiw6Dz7vSz3CfUIQ0gDfQi/w08WWCP706VHeDwX1rscAvn2Cc6/q3TbP9bMYoEvS04p5LPGeHtvX/PVyfv9JNqAbrRVmtuTAd1rQhiPNHK5JH5feweblxNOsluNH5iJ2tH70R/3LcbL6jiHS9DfoxzHPnX3arWpVF1ZZ4aZivePAOX8B9J7zbxdhhdU1eUNFt+sEuGyA6VsTsHf8fZeXpbPwy1OBRMmNiJ3wG+VQC7guTMjnhs7kljuWlhZ1MlsnGroX7y51x2l78r3ntwiXkpyfpOBiDezTHPu8kYMNkLaZWeo4bygR04SD75GmjwkYGAXKSvL2XMqT8iCO8wQRrKneIeBgmQKojolj5EQlQIYptCzHjq0kVVout5a"

        private const val OPENSSH_KAT_SK_B64 =
            "AdjfWRUtikTjmiXmd17xigBEsg5YwsQ0asN8J9FSF2xb6mwkVGF7+0hHnrixO3EamBFrc/fsrDD68d2bT6F9aA=="

        private const val OPENSSH_KAT_S_B64 =
            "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"
    }
}
