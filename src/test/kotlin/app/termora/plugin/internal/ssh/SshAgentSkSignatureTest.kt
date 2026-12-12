package app.termora.plugin.internal.ssh

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
import app.termora.ssh.SshExtensions
import app.termora.ssh.mldsa.MlDsa44Ed25519
import app.termora.ssh.mldsa.MlDsa44Ed25519PublicKey
import app.termora.ssh.mldsa.MlDsa44Ed25519Signature
import com.formdev.flatlaf.util.SystemInfo
import org.apache.sshd.agent.SshAgentConstants
import org.apache.sshd.agent.local.ChannelAgentForwardingFactory
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKey
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.impl.SkECDSAPublicKeyEntryDecoder
import org.apache.sshd.common.config.keys.impl.SkED25519PublicKeyEntryDecoder
import org.apache.sshd.common.config.keys.u2f.SkED25519PublicKey
import org.apache.sshd.common.config.keys.u2f.SkEcdsaPublicKey
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.signature.SignatureECDSA
import org.apache.sshd.common.signature.SignatureSkECDSA
import org.apache.sshd.common.signature.SignatureSkED25519
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.eclipse.jgit.transport.SshConstants
import org.eclipse.jgit.transport.sshd.agent.Connector
import org.eclipse.jgit.transport.sshd.agent.ConnectorFactory
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import java.io.File
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SshAgentSkSignatureTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun registerExtensions() {
            SshExtensions.register()
        }

        private fun generateEd25519KeyPair(): KeyPair {
            val generator = SecurityUtils.getKeyPairGenerator(SecurityUtils.EDDSA)
            return generator.generateKeyPair()
        }

        private fun generateNistP256KeyPair(): KeyPair {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            return generator.generateKeyPair()
        }

        private fun generateRsaKeyPair(): KeyPair {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048)
            return generator.generateKeyPair()
        }

        private fun encodeSignResponse(signatureBlob: ByteArray): ByteArray {
            val reply = ByteArrayBuffer()
            reply.putByte(SshAgentConstants.SSH2_AGENT_SIGN_RESPONSE)
            reply.putBytes(signatureBlob)
            return reply.compactData
        }

        private fun encodeSkSignaturePayload(rawSig: ByteArray, flags: Byte, counter: Long): ByteArray {
            val payload = ByteArrayBuffer()
            payload.putBytes(rawSig)
            payload.putByte(flags)
            payload.putUInt(counter)
            return payload.compactData
        }

        private fun encodeSkSignatureBlob(algo: String, rawSig: ByteArray, flags: Byte, counter: Long): ByteArray {
            val blob = ByteArrayBuffer()
            blob.putString(algo)
            blob.putRawBytes(encodeSkSignaturePayload(rawSig, flags, counter))
            return blob.compactData
        }

        private fun encodeNormalSignatureBlob(algo: String, rawSig: ByteArray): ByteArray {
            val blob = ByteArrayBuffer()
            blob.putString(algo)
            blob.putBytes(rawSig)
            return blob.compactData
        }

        private fun buildSkSignedPayload(appName: String, flags: Byte, counter: Long, data: ByteArray): ByteArray {
            val sha256 = MessageDigest.getInstance("SHA-256")
            val appDigest = sha256.digest(appName.toByteArray(StandardCharsets.UTF_8))
            sha256.reset()
            val dataDigest = sha256.digest(data)
            val buf = ByteArrayBuffer()
            buf.putRawBytes(appDigest)
            buf.putByte(flags)
            buf.putUInt(counter)
            buf.putRawBytes(dataDigest)
            return buf.compactData
        }

        private fun parseSignRequest(message: ByteArray): ParsedSignRequest {
            assertTrue(message.size >= 5, "Connector.rpc message must include 5-byte prefix")
            val buf = ByteArrayBuffer(message)
            val lengthPlaceholder = buf.int
            val command = buf.byte
            val key = buf.publicKey
            val data = buf.bytes
            val flags = buf.int
            assertEquals(0, buf.available(), "Unexpected trailing bytes in SSH2_AGENTC_SIGN_REQUEST")
            return ParsedSignRequest(lengthPlaceholder, command, key, data, flags)
        }

        private fun createSessionProxy(attributes: MutableMap<AttributeRepository.AttributeKey<*>, Any?>): Session {
            return Proxy.newProxyInstance(
                Session::class.java.classLoader,
                arrayOf(Session::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAttribute" -> attributes[args[0] as AttributeRepository.AttributeKey<*>]
                    "setAttribute" -> {
                        val key = args[0] as AttributeRepository.AttributeKey<*>
                        val prev = attributes[key]
                        attributes[key] = args[1]
                        prev
                    }
                    "removeAttribute" -> attributes.remove(args[0] as AttributeRepository.AttributeKey<*>)
                    "toString" -> "TestSessionProxy"
                    "hashCode" -> System.identityHashCode(attributes)
                    "equals" -> false
                    else -> throw UnsupportedOperationException("Unexpected method: ${method.name}")
                }
            } as Session
        }
    }

    private data class ParsedSignRequest(
        val lengthPlaceholder: Int,
        val command: Byte,
        val key: PublicKey,
        val data: ByteArray,
        val flags: Int,
    )

    private class FakeAgentConnector(
        var connectResult: Boolean = true,
        var onRpc: (Byte, ByteArray) -> ByteArray = { _, _ -> byteArrayOf(SshAgentConstants.SSH_AGENT_FAILURE) },
    ) : Connector {
        var connectCount = 0
        var closeCount = 0
        val rpcCalls = mutableListOf<Pair<Byte, ByteArray>>()

        override fun connect(): Boolean {
            connectCount++
            return connectResult
        }

        override fun close() {
            closeCount++
        }

        override fun rpc(command: Byte, message: ByteArray): ByteArray {
            rpcCalls.add(command to message.copyOf())
            return onRpc(command, message)
        }
    }

    /**
     * 验证 `sk-ssh-ed25519@openssh.com` 通过 SSH Agent 签名后完整保留 `string raw_sig || uint8 flags || uint32 counter`，
     * 且按 MINA SSHD `UserAuthPublicKey.appendSignature` 的 `putRawBytes` 拼装后可通过 `SignatureSkED25519` 验签。
     */
    @Test
    @DisplayName("SSH Agent 签名-sk-ssh-ed25519 完整保留 flags 与 counter 并通过验签")
    fun testSignSkEd25519PreservesFlagsAndCounterAndVerifies() {
        val delegateKeyPair = generateEd25519KeyPair()
        val appName = "ssh:"
        val skPublicKey = SkED25519PublicKey(appName, false, false, delegateKeyPair.public)
        val challenge = "openssh-sk-ed25519-userauth-challenge".toByteArray(StandardCharsets.UTF_8)
        val skFlags: Byte = 0x01
        val skCounter = 0x0000012AL

        val delegateSigner = SecurityUtils.getEDDSASigner()
        delegateSigner.initSigner(null, delegateKeyPair.private)
        val skSignedPayload = buildSkSignedPayload(appName, skFlags, skCounter, challenge)
        delegateSigner.update(null, skSignedPayload)
        val rawSig = delegateSigner.sign(null)
        assertEquals(64, rawSig.size)

        val expectedTrailingPayload = encodeSkSignaturePayload(rawSig, skFlags, skCounter)
        val signatureBlob = encodeSkSignatureBlob(
            SkED25519PublicKeyEntryDecoder.KEY_TYPE,
            rawSig,
            skFlags,
            skCounter,
        )

        var capturedRequest: ParsedSignRequest? = null
        val connector = FakeAgentConnector { cmd, msg ->
            assertEquals(SshAgentConstants.SSH2_AGENTC_SIGN_REQUEST, cmd)
            capturedRequest = parseSignRequest(msg)
            encodeSignResponse(signatureBlob)
        }

        val client = TermoraSshAgentClient(connector)
        val result = assertNotNull(client.sign(null, skPublicKey, SkED25519PublicKeyEntryDecoder.KEY_TYPE, challenge))

        val request = assertNotNull(capturedRequest)
        assertEquals(SshAgentConstants.SSH2_AGENTC_SIGN_REQUEST, request.command)
        assertEquals(skPublicKey, request.key)
        assertContentEquals(challenge, request.data)
        assertEquals(0, request.flags)

        assertEquals(SkED25519PublicKeyEntryDecoder.KEY_TYPE, result.key)
        assertContentEquals(expectedTrailingPayload, result.value)

        // 模拟 UserAuthPublicKey.appendSignature: putString(algo) + putRawBytes(sig)
        val wireSig = ByteArrayBuffer()
        wireSig.putString(result.key)
        wireSig.putRawBytes(result.value)
        assertContentEquals(signatureBlob, wireSig.compactData)

        val verifier = SignatureSkED25519()
        verifier.initVerifier(null, skPublicKey)
        verifier.update(null, challenge)
        assertTrue(verifier.verify(null, wireSig.compactData))
    }

    /**
     * 验证 `sk-ecdsa-sha2-nistp256@openssh.com` 通过 SSH Agent 签名后完整保留 `string raw_sig(mpint r||s) || uint8 flags || uint32 counter`，
     * 含 UP+UV 标志位与大端 counter，且可通过 `SignatureSkECDSA` 验签。
     */
    @Test
    @DisplayName("SSH Agent 签名-sk-ecdsa-sha2-nistp256 完整保留 flags 与 counter 并通过验签")
    fun testSignSkEcdsaNistP256PreservesFlagsAndCounterAndVerifies() {
        val delegateKeyPair = generateNistP256KeyPair()
        val appName = "ssh:corp.example"
        val skPublicKey = SkEcdsaPublicKey(appName, false, true, delegateKeyPair.public as ECPublicKey)
        val challenge = "openssh-sk-ecdsa-userauth-challenge".toByteArray(StandardCharsets.UTF_8)
        val skFlags: Byte = 0x05 // UP (0x01) | UV (0x04)
        val skCounter = 0x12345678L

        val delegateSigner = SignatureECDSA.SignatureECDSA256()
        delegateSigner.initSigner(null, delegateKeyPair.private)
        val skSignedPayload = buildSkSignedPayload(appName, skFlags, skCounter, challenge)
        delegateSigner.update(null, skSignedPayload)
        val rawSig = delegateSigner.sign(null)

        val expectedTrailingPayload = encodeSkSignaturePayload(rawSig, skFlags, skCounter)
        val signatureBlob = encodeSkSignatureBlob(
            SkECDSAPublicKeyEntryDecoder.KEY_TYPE,
            rawSig,
            skFlags,
            skCounter,
        )

        var capturedRequest: ParsedSignRequest? = null
        val connector = FakeAgentConnector { cmd, msg ->
            assertEquals(SshAgentConstants.SSH2_AGENTC_SIGN_REQUEST, cmd)
            capturedRequest = parseSignRequest(msg)
            encodeSignResponse(signatureBlob)
        }

        val client = TermoraSshAgentClient(connector)
        val result = assertNotNull(client.sign(null, skPublicKey, SkECDSAPublicKeyEntryDecoder.KEY_TYPE, challenge))

        val request = assertNotNull(capturedRequest)
        val requestKey = assertIs<SkEcdsaPublicKey>(request.key)
        assertEquals(appName, requestKey.appName)
        assertTrue(KeyUtils.compareECKeys(skPublicKey.delegatePublicKey, requestKey.delegatePublicKey))
        assertContentEquals(challenge, request.data)
        assertEquals(0, request.flags)

        assertEquals(SkECDSAPublicKeyEntryDecoder.KEY_TYPE, result.key)
        assertContentEquals(expectedTrailingPayload, result.value)

        val wireSig = ByteArrayBuffer()
        wireSig.putString(result.key)
        wireSig.putRawBytes(result.value)
        assertContentEquals(signatureBlob, wireSig.compactData)

        val verifier = SignatureSkECDSA()
        verifier.initVerifier(null, skPublicKey)
        verifier.update(null, challenge)
        assertTrue(verifier.verify(null, wireSig.compactData))
    }

    /**
     * 验证 RSA 密钥请求 `rsa-sha2-256` 与 `rsa-sha2-512` 时正确携带 `0x02` / `0x04` 标志位，并按常规密钥解包返回裸签名字节。
     */
    @Test
    @DisplayName("SSH Agent 签名-RSA SHA-2 正确传递 flags 并返回裸签名字节")
    fun testSignRsaSha2FlagsAndRawSignatureDecoding() {
        val rsaKeyPair = generateRsaKeyPair()
        val data = "rsa-auth-payload".toByteArray(StandardCharsets.UTF_8)
        val fakeSha256Sig = ByteArray(256) { (it + 1).toByte() }
        val fakeSha512Sig = ByteArray(256) { (255 - it).toByte() }

        val requests = mutableListOf<ParsedSignRequest>()
        val connector = FakeAgentConnector { _, msg ->
            val req = parseSignRequest(msg)
            requests.add(req)
            when (req.flags) {
                TermoraSshAgentClient.SSH_AGENT_RSA_SHA2_256 -> encodeSignResponse(
                    encodeNormalSignatureBlob(KeyUtils.RSA_SHA256_KEY_TYPE_ALIAS, fakeSha256Sig)
                )
                TermoraSshAgentClient.SSH_AGENT_RSA_SHA2_512 -> encodeSignResponse(
                    encodeNormalSignatureBlob(KeyUtils.RSA_SHA512_KEY_TYPE_ALIAS, fakeSha512Sig)
                )
                else -> error("Unexpected RSA flags: ${req.flags}")
            }
        }

        val client = TermoraSshAgentClient(connector)
        val res256 = assertNotNull(client.sign(null, rsaKeyPair.public, KeyUtils.RSA_SHA256_KEY_TYPE_ALIAS, data))
        val res512 = assertNotNull(client.sign(null, rsaKeyPair.public, KeyUtils.RSA_SHA512_KEY_TYPE_ALIAS, data))

        assertEquals(2, requests.size)
        assertEquals(0x02, requests[0].flags)
        assertEquals(0x04, requests[1].flags)
        assertEquals(KeyUtils.RSA_SHA256_KEY_TYPE_ALIAS, res256.key)
        assertContentEquals(fakeSha256Sig, res256.value)
        assertEquals(KeyUtils.RSA_SHA512_KEY_TYPE_ALIAS, res512.key)
        assertContentEquals(fakeSha512Sig, res512.value)
    }

    /**
     * 验证常规 `ssh-ed25519` 密钥签名请求 flags 为 0 且解包返回 64 字节裸签名。
     */
    @Test
    @DisplayName("SSH Agent 签名-ssh-ed25519 请求 flags 为 0 且返回裸签名")
    fun testSignEd25519ReturnsRawSignature() {
        val keyPair = generateEd25519KeyPair()
        val data = "ed25519-auth-payload".toByteArray(StandardCharsets.UTF_8)
        val rawSig = ByteArray(64) { (it * 3).toByte() }

        var capturedRequest: ParsedSignRequest? = null
        val connector = FakeAgentConnector { _, msg ->
            capturedRequest = parseSignRequest(msg)
            encodeSignResponse(encodeNormalSignatureBlob(KeyPairProvider.SSH_ED25519, rawSig))
        }

        val client = TermoraSshAgentClient(connector)
        val result = assertNotNull(client.sign(null, keyPair.public, KeyPairProvider.SSH_ED25519, data))

        val request = assertNotNull(capturedRequest)
        assertEquals(0, request.flags)
        assertTrue(KeyUtils.compareKeys(keyPair.public, request.key))
        assertEquals(KeyPairProvider.SSH_ED25519, result.key)
        assertContentEquals(rawSig, result.value)
    }

    /**
     * 验证扩展算法 `ssh-mldsa44-ed25519` 通过 SSH Agent 签名时请求编码、响应解包及 2484 字节组合签名验签均完整无损。
     */
    @Test
    @DisplayName("SSH Agent 签名-ssh-mldsa44-ed25519 保持 2484 字节组合签名并通过验签")
    fun testSignMlDsa44Ed25519ReturnsCompositeSignatureAndVerifies() {
        val keyPair = MlDsa44Ed25519.generateKeyPair()
        val publicKey = assertIs<MlDsa44Ed25519PublicKey>(keyPair.public)
        val data = "mldsa44-ed25519-auth-payload".toByteArray(StandardCharsets.UTF_8)

        val signer = MlDsa44Ed25519Signature()
        signer.initSigner(null, keyPair.private)
        signer.update(null, data)
        val rawSig = signer.sign(null)
        assertEquals(MlDsa44Ed25519.COMPOSITE_SIGNATURE_SIZE, rawSig.size)

        var capturedRequest: ParsedSignRequest? = null
        val connector = FakeAgentConnector { _, msg ->
            capturedRequest = parseSignRequest(msg)
            encodeSignResponse(encodeNormalSignatureBlob(MlDsa44Ed25519.KEY_TYPE, rawSig))
        }

        val client = TermoraSshAgentClient(connector)
        val result = assertNotNull(client.sign(null, publicKey, MlDsa44Ed25519.KEY_TYPE, data))

        val request = assertNotNull(capturedRequest)
        assertEquals(0, request.flags)
        assertEquals(publicKey, request.key)
        assertEquals(MlDsa44Ed25519.KEY_TYPE, result.key)
        assertContentEquals(rawSig, result.value)

        val wireSig = ByteArrayBuffer()
        wireSig.putString(result.key)
        wireSig.putBytes(result.value)

        val verifier = MlDsa44Ed25519Signature()
        verifier.initVerifier(null, publicKey)
        verifier.update(null, data)
        assertTrue(verifier.verify(null, wireSig.compactData))
    }

    /**
     * 验证 `getIdentities()` 能同时解析安全密钥、普通密钥与 ML-DSA 扩展密钥，并安全跳过未知算法公钥。
     */
    @Test
    @DisplayName("SSH Agent 列举-解析 SK 与扩展密钥并跳过未知公钥")
    fun testGetIdentitiesDecodesSkAndExtensionsAndSkipsUnknownKey() {
        val edKp = generateEd25519KeyPair()
        val skEdPub = SkED25519PublicKey("ssh:", false, false, edKp.public)
        val ecKp = generateNistP256KeyPair()
        val skEcPub = SkEcdsaPublicKey("ssh:work", false, false, ecKp.public as ECPublicKey)
        val mldsaPub = MlDsa44Ed25519.generateKeyPair().public

        val unknownBlob = ByteArrayBuffer().apply {
            putString("ssh-unsupported-future-algo")
            putBytes(byteArrayOf(1, 2, 3, 4))
        }.compactData

        val answer = ByteArrayBuffer().apply {
            putByte(SshAgentConstants.SSH2_AGENT_IDENTITIES_ANSWER)
            putInt(5)
            putPublicKey(skEdPub)
            putString("yubikey-ed25519")
            putBytes(unknownBlob)
            putString("unknown-key")
            putPublicKey(skEcPub)
            putString("hello-ecdsa")
            putPublicKey(edKp.public)
            putString("plain-ed25519")
            putPublicKey(mldsaPub)
            putString("mldsa-key")
        }.compactData

        val connector = FakeAgentConnector { cmd, _ ->
            assertEquals(SshAgentConstants.SSH2_AGENTC_REQUEST_IDENTITIES, cmd)
            answer
        }

        val client = TermoraSshAgentClient(connector)
        val identities = client.getIdentities().toList()

        assertEquals(4, identities.size)
        assertEquals(skEdPub, identities[0].key)
        assertEquals("yubikey-ed25519", identities[0].value)
        assertEquals(skEcPub, identities[1].key)
        assertEquals("hello-ecdsa", identities[1].value)
        assertTrue(KeyUtils.compareKeys(edKp.public, identities[2].key))
        assertEquals("plain-ed25519", identities[2].value)
        assertEquals(mldsaPub, identities[3].key)
        assertEquals("mldsa-key", identities[3].value)
    }

    /**
     * 验证在发送阻塞性的 `SSH2_AGENTC_SIGN_REQUEST` RPC 之前会先触发会话上的签名等待通知回调；
     * 回调抛异常时不阻断签名；`session == null`（Agent 转发）时不触发。
     */
    @Test
    @DisplayName("SSH Agent 签名-发送 RPC 前触发等待签名通知回调")
    fun testSignNotifiesSessionReporterBeforeRpcAndIgnoresNullSession() {
        val edKp = generateEd25519KeyPair()
        val rawSig = ByteArray(64) { 7 }
        val events = mutableListOf<String>()
        val connector = FakeAgentConnector { _, _ ->
            events.add("rpc")
            encodeSignResponse(encodeNormalSignatureBlob(KeyPairProvider.SSH_ED25519, rawSig))
        }

        val attributes = mutableMapOf<AttributeRepository.AttributeKey<*>, Any?>()
        attributes[SshClients.AGENT_SIGNING_REPORTER] = {
            events.add("notify")
        }
        val session: SessionContext = createSessionProxy(attributes)

        val client = TermoraSshAgentClient(connector)
        client.sign(session, edKp.public, KeyPairProvider.SSH_ED25519, byteArrayOf(1, 2, 3))
        assertEquals(listOf("notify", "rpc"), events)

        // Agent 转发场景（session == null）不触发终端等待通知
        events.clear()
        client.sign(null, edKp.public, KeyPairProvider.SSH_ED25519, byteArrayOf(1, 2, 3))
        assertEquals(listOf("rpc"), events)

        // 回调异常不影响实际签名
        events.clear()
        attributes[SshClients.AGENT_SIGNING_REPORTER] = {
            events.add("notify-fail")
            throw IllegalStateException("ui callback failed")
        }
        val res = assertNotNull(client.sign(session, edKp.public, KeyPairProvider.SSH_ED25519, byteArrayOf(1, 2, 3)))
        assertEquals(listOf("notify-fail", "rpc"), events)
        assertContentEquals(rawSig, res.value)
    }

    /**
     * 验证 `SshAgentFactory` 的转发工厂列表、`IdentityAgent=none` 禁用、自定义端点透传以及客户端关闭生命周期。
     */
    @Test
    @DisplayName("SSH Agent 工厂-转发工厂、IdentityAgent 解析与关闭生命周期")
    fun testSshAgentFactoryResolutionForwardingAndLifecycle() {
        val capturedArgs = mutableListOf<Pair<String?, File?>>()
        val fakeConnector = FakeAgentConnector()
        val connectorFactory = object : ConnectorFactory {
            override fun create(identityAgent: String?, homeDir: File?): Connector {
                capturedArgs.add(identityAgent to homeDir)
                return fakeConnector
            }

            override fun isSupported(): Boolean = true
            override fun getName(): String = "fake"
            override fun getSupportedConnectors(): Collection<ConnectorFactory.ConnectorDescriptor> = emptyList()
            override fun getDefaultConnector(): ConnectorFactory.ConnectorDescriptor? = null
        }

        val home = File("/tmp/fake-home")
        val agentFactory = SshAgentFactory(connectorFactory, home)

        assertEquals(
            listOf(ChannelAgentForwardingFactory.OPENSSH, ChannelAgentForwardingFactory.IETF),
            agentFactory.getChannelForwardingFactories(null),
        )
        assertNull(agentFactory.createServer(null))

        // IdentityAgent=none -> 返回 null 且不创建 Connector
        val noneSession = createSessionProxy(mutableMapOf(UserAuthPublicKey.IDENTITY_AGENT to SshConstants.NONE))
        assertNull(agentFactory.createClient(noneSession, null))
        assertTrue(capturedArgs.isEmpty())

        // 指定管道路径 -> 正确透传 identityAgent 与 homeDir
        val customEndpoint = "\\\\.\\pipe\\openssh-ssh-agent"
        val customSession = createSessionProxy(mutableMapOf(UserAuthPublicKey.IDENTITY_AGENT to customEndpoint))
        val agent = assertIs<TermoraSshAgentClient>(agentFactory.createClient(customSession, null))
        assertEquals<List<Pair<String?, File?>>>(listOf(customEndpoint to home), capturedArgs)

        assertTrue(agent.isOpen)
        agent.close()
        agent.close()
        assertFalse(agent.isOpen)
        assertEquals(1, fakeConnector.closeCount)
        assertTrue(agent.getIdentities().toList().isEmpty())
        assertNull(agent.sign(null, generateEd25519KeyPair().public, KeyPairProvider.SSH_ED25519, byteArrayOf(1)))
    }

    /**
     * 验证异常边界：Agent 返回失败响应、安全密钥签名体被截断、以及算法与公钥类型不匹配时均正确抛错。
     */
    @Test
    @DisplayName("SSH Agent 签名-拒绝响应、截断载荷与算法不匹配时正确抛错")
    fun testSignErrorConditions() {
        val edKp = generateEd25519KeyPair()
        val rsaKp = generateRsaKeyPair()
        val skEdPub = SkED25519PublicKey("ssh:", false, false, edKp.public)

        // 算法不匹配 -> 在连接/RPC 前抛出 IllegalArgumentException
        val unusedConnector = FakeAgentConnector()
        val mismatchClient = TermoraSshAgentClient(unusedConnector)
        assertFailsWith<IllegalArgumentException> {
            mismatchClient.sign(null, rsaKp.public, KeyPairProvider.SSH_ED25519, byteArrayOf(1))
        }
        assertEquals(0, unusedConnector.connectCount)

        // SSH_AGENT_FAILURE -> 抛出 SshException
        val failureClient = TermoraSshAgentClient(
            FakeAgentConnector { _, _ -> byteArrayOf(SshAgentConstants.SSH_AGENT_FAILURE) }
        )
        assertFailsWith<SshException> {
            failureClient.sign(null, edKp.public, KeyPairProvider.SSH_ED25519, byteArrayOf(1))
        }

        // 安全密钥签名体在算法名后无剩余字节 -> 抛出 SshException
        val truncatedBlob = ByteArrayBuffer().apply {
            putString(SkED25519PublicKeyEntryDecoder.KEY_TYPE)
        }.compactData
        val truncatedClient = TermoraSshAgentClient(
            FakeAgentConnector { _, _ -> encodeSignResponse(truncatedBlob) }
        )
        assertFailsWith<SshException> {
            truncatedClient.sign(null, skEdPub, SkED25519PublicKeyEntryDecoder.KEY_TYPE, byteArrayOf(1))
        }
    }

    /**
     * 端到端验证通过 `SshClients.openClient` + `SshClients.openSession` 连接真实嵌入式 MINA SSHD 服务端时，
     * `SshAgentFactory` 正确从 `JGitClientSession` 读取 `IdentityAgent`、完成 `sk-ssh-ed25519@openssh.com` 公钥认证、
     * 在 `Authenticating` 与 `Authenticated` 之间上报 `ConnectionStage.AgentSigning`，并在认证结束后清理会话回调属性。
     */
    @Test
    @DisplayName("SSH Agent 端到端-sk-ssh-ed25519 公钥认证通过并上报 AgentSigning 阶段")
    fun testEndToEndSkEd25519AgentAuthenticationAndProgressStage() {
        val delegateKeyPair = generateEd25519KeyPair()
        val appName = "ssh:"
        val skPublicKey = SkED25519PublicKey(appName, false, false, delegateKeyPair.public)
        val expectedAgentEndpoint = if (SystemInfo.isWindows) {
            "\\\\.\\pipe\\termora-test-sk-agent"
        } else {
            "/tmp/termora-test-sk-agent.sock"
        }

        val capturedEndpoints = Collections.synchronizedList(mutableListOf<String?>())
        val connectorFactory = object : ConnectorFactory {
            override fun create(identityAgent: String?, homeDir: File?): Connector {
                capturedEndpoints.add(identityAgent)
                return FakeAgentConnector { cmd, msg ->
                    when (cmd) {
                        SshAgentConstants.SSH2_AGENTC_REQUEST_IDENTITIES -> ByteArrayBuffer().apply {
                            putByte(SshAgentConstants.SSH2_AGENT_IDENTITIES_ANSWER)
                            putInt(1)
                            putPublicKey(skPublicKey)
                            putString("test-sk-ed25519")
                        }.compactData

                        SshAgentConstants.SSH2_AGENTC_SIGN_REQUEST -> {
                            val req = parseSignRequest(msg)
                            val flags: Byte = 0x01
                            val counter = 42L
                            val signer = SecurityUtils.getEDDSASigner()
                            signer.initSigner(null, delegateKeyPair.private)
                            signer.update(null, buildSkSignedPayload(appName, flags, counter, req.data))
                            val rawSig = signer.sign(null)
                            encodeSignResponse(
                                encodeSkSignatureBlob(SkED25519PublicKeyEntryDecoder.KEY_TYPE, rawSig, flags, counter)
                            )
                        }

                        else -> byteArrayOf(SshAgentConstants.SSH_AGENT_FAILURE)
                    }
                }
            }

            override fun isSupported(): Boolean = true
            override fun getName(): String = "fake-e2e"
            override fun getSupportedConnectors(): Collection<ConnectorFactory.ConnectorDescriptor> = emptyList()
            override fun getDefaultConnector(): ConnectorFactory.ConnectorDescriptor? = null
        }

        val serverHostKey = generateRsaKeyPair()
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(serverHostKey)
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "fido" && KeyUtils.compareKeys(skPublicKey, key)
            }
            start()
        }

        try {
            val host = Host(
                name = "sk-agent-e2e",
                protocol = "SSH",
                host = "127.0.0.1",
                port = server.port,
                username = "fido",
                authentication = Authentication.No.copy(
                    type = AuthenticationType.SSHAgent,
                    password = expectedAgentEndpoint,
                ),
            )
            val stages = Collections.synchronizedList(mutableListOf<SshClients.ConnectionStage>())
            val client = SshClients.openClient(host).apply {
                serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                agentFactory = SshAgentFactory(connectorFactory, null)
            }
            try {
                val session = SshClients.openSession(host, client) { stages.add(it.stage) }
                try {
                    assertTrue(session.isAuthenticated)
                    assertEquals(listOf(expectedAgentEndpoint), capturedEndpoints.toList())
                    val authIndex = stages.indexOf(SshClients.ConnectionStage.Authenticating)
                    val signingIndex = stages.indexOf(SshClients.ConnectionStage.AgentSigning)
                    val authedIndex = stages.indexOf(SshClients.ConnectionStage.Authenticated)
                    assertTrue(authIndex >= 0, "Expected Authenticating stage in $stages")
                    assertTrue(signingIndex > authIndex, "Expected AgentSigning after Authenticating in $stages")
                    assertTrue(authedIndex > signingIndex, "Expected Authenticated after AgentSigning in $stages")
                    assertNull(session.getAttribute(SshClients.AGENT_SIGNING_REPORTER))
                } finally {
                    session.close(true)
                }
            } finally {
                client.close()
            }
        } finally {
            server.stop(true)
        }
    }
}
