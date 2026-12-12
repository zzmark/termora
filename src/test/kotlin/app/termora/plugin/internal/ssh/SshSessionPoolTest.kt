package app.termora.plugin.internal.ssh

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Timeout(20, unit = TimeUnit.SECONDS)
class SshSessionPoolTest {

    companion object {
        private val hostKeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }

    /**
     * 对同一底层 `ClientSession` 多次注册共享句柄，验证引用计数递增与事件通知；关闭非最后一个句柄时底层会话和 `SshClient` 保持打开，最后一个关闭后才彻底释放。
     */
    @Test
    @DisplayName("会话池-共享引用计数递增并在最后句柄关闭时释放会话与客户端")
    fun testSharedSessionReferenceCountAndClosingBehavior() {
        startTestSshServer().use { server ->
            val (client, rawSession) = openAuthenticatedSession(server)
            val events = AtomicInteger(0)
            val listener = SshSessionPool.addChangeListener { events.incrementAndGet() }

            try {
                val pooled1 = SshSessionPool.register(rawSession, client)
                assertEquals(1, SshSessionPool.referenceCount(pooled1))
                assertEquals(1, events.get())

                val pooled2 = SshSessionPool.register(pooled1, client)
                assertSame(pooled1, pooled2)
                assertEquals(2, SshSessionPool.referenceCount(pooled1))
                assertEquals(2, events.get())

                pooled2.close(true)?.await()
                assertTrue(pooled1.isOpen)
                assertTrue(client.isOpen)
                assertEquals(1, SshSessionPool.referenceCount(pooled1))
                assertEquals(3, events.get())

                pooled1.close(true)?.await()
                assertFalse(pooled1.isOpen)
                assertFalse(rawSession.isOpen)
                assertTrue(client.isClosing || client.isClosed)
                assertEquals(0, SshSessionPool.referenceCount(pooled1))
                assertEquals(0, SshSessionPool.referenceCount(rawSession))
                assertEquals(4, events.get())
            } finally {
                listener.dispose()
                runCatching { rawSession.close(true).await() }
                runCatching { client.close(true) }
            }
        }
    }

    /**
     * 验证通过 `Disposable.dispose()` 注销变更监听器后，后续会话注册或关闭不再触发该监听器。
     */
    @Test
    @DisplayName("会话池-释放变更监听器后不再接收池事件")
    fun testDisposedChangeListenerStopsReceivingEvents() {
        startTestSshServer().use { server ->
            val (client, rawSession) = openAuthenticatedSession(server)
            val events = AtomicInteger(0)
            val listener = SshSessionPool.addChangeListener { events.incrementAndGet() }

            try {
                val pooled = SshSessionPool.register(rawSession, client)
                assertEquals(1, events.get())

                listener.dispose()
                pooled.close(true)?.await()
                assertEquals(1, events.get())
            } finally {
                listener.dispose()
                runCatching { rawSession.close(true).await() }
                runCatching { client.close(true) }
            }
        }
    }

    /**
     * 验证 `referenceCount` 对 null 会话返回 0，对未纳入会话池的打开会话返回 1，关闭后返回 0。
     */
    @Test
    @DisplayName("会话池-空句柄与未入池会话返回正确的引用计数")
    fun testReferenceCountForNullAndUnregisteredSessions() {
        assertEquals(0, SshSessionPool.referenceCount(null))

        startTestSshServer().use { server ->
            val (client, rawSession) = openAuthenticatedSession(server)
            try {
                assertEquals(1, SshSessionPool.referenceCount(rawSession))
                rawSession.close(true).await()
                assertEquals(0, SshSessionPool.referenceCount(rawSession))
            } finally {
                runCatching { client.close(true) }
            }
        }
    }

    /**
     * 验证 `SshHandler.close()` 会依次关闭通道和会话并将二者引用置空，交由会话池管理或已关闭的客户端可幂等重复调用。
     */
    @Test
    @DisplayName("会话池-SshHandler 关闭通道与会话且支持幂等重复调用")
    fun testSshHandlerCloseClosesChannelAndSessionIdempotently() {
        startTestSshServer().use { server ->
            val (client, rawSession) = openAuthenticatedSession(server)
            val pooled = SshSessionPool.register(rawSession, client)
            val channel = pooled.createExecChannel("noop").apply {
                open().verify(Duration.ofSeconds(5))
            }
            val handler = SshHandler(client = client, session = pooled, channel = channel)

            try {
                handler.close()
                assertFalse(channel.isOpen)
                assertFalse(pooled.isOpen)
                assertNull(handler.channel)
                assertNull(handler.session)
                assertNull(handler.client)

                // 重复关闭应直接空操作而不抛异常
                handler.close()
            } finally {
                runCatching { pooled.close(true)?.await() }
                runCatching { client.close(true) }
            }
        }
    }

    private fun startTestSshServer(): SshServer {
        return SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(hostKeyPair)
            passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                username == "test" && password == "secret"
            }
            commandFactory = CommandFactory { _, _ ->
                object : Command {
                    private var callback: ExitCallback? = null
                    override fun setInputStream(inStream: InputStream?) = Unit
                    override fun setOutputStream(out: OutputStream?) = Unit
                    override fun setErrorStream(err: OutputStream?) = Unit
                    override fun setExitCallback(callback: ExitCallback?) {
                        this.callback = callback
                    }

                    override fun start(channel: ChannelSession?, env: Environment?) = Unit
                    override fun destroy(channel: ChannelSession?) {
                        callback?.onExit(0)
                    }
                }
            }
            start()
        }
    }

    private fun openAuthenticatedSession(server: SshServer): Pair<SshClient, ClientSession> {
        val client = SshClient.setUpDefaultClient().apply {
            serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            CoreModuleProperties.IO_CONNECT_TIMEOUT.set(this, Duration.ofSeconds(10))
            start()
        }
        val session = client.connect("test", "127.0.0.1", server.port).verify(Duration.ofSeconds(5)).session
        session.addPasswordIdentity("secret")
        assertTrue(session.auth().verify(Duration.ofSeconds(5)).isSuccess)
        return client to session
    }
}
