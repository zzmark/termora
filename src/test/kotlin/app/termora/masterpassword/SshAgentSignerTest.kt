package app.termora.masterpassword

import app.termora.ssh.SshExtensions
import app.termora.ssh.mldsa.MlDsa44Ed25519
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.PublicKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 不连接真实 `ssh-agent` 的纯单测，覆盖 OpenSSH 公钥解析、wire blob 往返以及签名 flags 编码。
 */
class SshAgentSignerTest {

    /**
     * 稳定的 ed25519 OpenSSH 公钥（由 `ssh-keygen` 生成的固定测试文本）。
     */
    private val ed25519Openssh =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFirSvLiSLHYzdkNPGQ5UbkilQgYFzSpyGBennBZ7/B7 task5-stable"

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 验证 `parsePublicKey` 可以正确解析标准 OpenSSH `ssh-ed25519` 文本公钥。
     */
    @Test
    @DisplayName("公钥解析-正确解析 OpenSSH ed25519 文本")
    fun testParsePublicKeyEd25519() {
        val key = SshAgentSigner.parsePublicKey(ed25519Openssh)
        assertNotNull(key)
        assertEquals("EdDSA", key.algorithm)
    }

    /**
     * 验证 `parsePublicKey` 对非法公钥文本抛出 `IllegalArgumentException`。
     */
    @Test
    @DisplayName("公钥解析-拒绝非法文本格式")
    fun testParsePublicKeyRejectsInvalidInput() {
        assertFailsWith<IllegalArgumentException> {
            SshAgentSigner.parsePublicKey("not a key")
        }
    }

    /**
     * 验证 RSA 公钥经裸公钥 wire blob 编码后再由 `SshAgentSigner.parseBlob` 解析，结果与原公钥一致。
     */
    @Test
    @DisplayName("Blob往返-RSA 裸公钥往返一致")
    fun testKeyBlobRoundTripRsa() {
        val rsa = rsaPublicKey()
        val blob = keyBlob(rsa)
        assertTrue(blob.size > 11)

        val parsed = SshAgentSigner.parseBlob(blob)
        assertEquals("RSA", parsed.algorithm)
        assertEquals(rsa, parsed)
    }

    /**
     * 验证 Ed25519 公钥经裸公钥 wire blob 编码后，可由 `SshAgentSigner.parseBlob` 还原为相等公钥。
     */
    @Test
    @DisplayName("Blob往返-Ed25519 裸公钥往返一致")
    fun testKeyBlobRoundTripEd25519() {
        val ed = SshAgentSigner.parsePublicKey(ed25519Openssh)
        val blob = keyBlob(ed)
        val parsed = SshAgentSigner.parseBlob(blob)
        assertEquals(ed, parsed)
    }

    /**
     * 验证 `Ed25519` 身份在完整 `SSH_AGENT_IDENTITIES_ANSWER` 解码后经 `SshAgentSigner.parseBlob` 能准确还原。
     */
    @Test
    @DisplayName("协议往返-Ed25519 经 decodeIdentitiesAnswer 与 parseBlob 完整往返")
    fun testIdentitiesAnswerRoundTripEd25519() {
        val ed = SshAgentSigner.parsePublicKey(ed25519Openssh)
        val answer = encodeIdentitiesAnswer(keyBlob(ed) to "ed25519-key")

        val blobs = SshAgentWire.decodeIdentitiesAnswer(answer)
        assertEquals(1, blobs.size)
        assertTrue(blobs[0].contentEquals(SshAgentSigner.extractKeyBlob(ed25519Openssh)))
        assertEquals(ed, SshAgentSigner.parseBlob(blobs[0]))
    }

    /**
     * 验证 `ssh-mldsa44-ed25519` 身份在完整 `SSH_AGENT_IDENTITIES_ANSWER` 解码后经 `SshAgentSigner.parseBlob` 能准确还原，
     * 并同时校验其 OpenSSH 文本解析与 blob 提取保持一致。
     */
    @Test
    @DisplayName("协议往返-ML-DSA-44-Ed25519 经 decodeIdentitiesAnswer 与 parseBlob 完整往返")
    fun testIdentitiesAnswerRoundTripMlDsa44Ed25519() {
        val kp = MlDsa44Ed25519.generateKeyPair()
        val pub = kp.public
        val openSshText = ByteArrayOutputStream().use { out ->
            OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(pub, "mldsa-agent", out)
            out.toString(StandardCharsets.UTF_8).trim()
        }
        assertEquals(pub, SshAgentSigner.parsePublicKey(openSshText))

        val rawBlob = keyBlob(pub)
        assertTrue(rawBlob.contentEquals(SshAgentSigner.extractKeyBlob(openSshText)))

        val answer = encodeIdentitiesAnswer(rawBlob to "mldsa-agent")
        val blobs = SshAgentWire.decodeIdentitiesAnswer(answer)
        assertEquals(1, blobs.size)
        assertEquals(pub, SshAgentSigner.parseBlob(blobs[0]))
    }

    /**
     * 验证一次 `SSH_AGENT_IDENTITIES_ANSWER` 携带多个不同算法身份时，解码与解析顺序和结果均正确。
     */
    @Test
    @DisplayName("协议往返-混合身份列表完整解码与解析")
    fun testIdentitiesAnswerRoundTripMixedKeys() {
        val ed = SshAgentSigner.parsePublicKey(ed25519Openssh)
        val mlDsa = MlDsa44Ed25519.generateKeyPair().public
        val answer = encodeIdentitiesAnswer(
            keyBlob(ed) to "ed",
            keyBlob(mlDsa) to "mldsa",
        )

        val parsed = SshAgentWire.decodeIdentitiesAnswer(answer).map { SshAgentSigner.parseBlob(it) }
        assertEquals(listOf(ed, mlDsa), parsed)
    }

    /**
     * 验证构造 RSA 签名请求时尾部 `flags` 携带 `SSH_AGENT_RSA_SHA2_256`（`0x02`）。
     */
    @Test
    @DisplayName("签名请求-RSA 携带 sha2-256 标志位")
    fun testSignRequestRsaSha256Flag() {
        val blob = byteArrayOf(0x11, 0x22)
        val data = byteArrayOf(0x33)
        val payload = SshAgentWire.encodeSignRequest(
            blob, data, SshAgentWire.SSH_AGENT_RSA_SHA2_256
        )
        val tail = payload.takeLast(4).map { it.toInt() and 0xFF }
        assertEquals(listOf(0, 0, 0, 2), tail)
    }

    // ---- helpers ----

    private fun rsaPublicKey(): PublicKey {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        return kp.public
    }

    /** 构造不包含外层 4 字节长度前缀的 SSH wire 裸公钥 blob（与 `ssh-agent` 协议一致）。 */
    private fun keyBlob(key: PublicKey): ByteArray {
        val buf = ByteArrayBuffer()
        buf.putRawPublicKey(key)
        return buf.compactData
    }

    /** 编码 `SSH_AGENT_IDENTITIES_ANSWER` 响应体：`type(12) | count | [string(blob) | string(comment)]...`。 */
    private fun encodeIdentitiesAnswer(vararg entries: Pair<ByteArray, String>): ByteArray {
        return ByteArrayBuffer().apply {
            putByte(SshAgentWire.SSH_AGENT_IDENTITIES_ANSWER)
            putUInt(entries.size.toLong())
            for ((blob, comment) in entries) {
                putBytes(blob)
                putString(comment)
            }
        }.compactData
    }
}
