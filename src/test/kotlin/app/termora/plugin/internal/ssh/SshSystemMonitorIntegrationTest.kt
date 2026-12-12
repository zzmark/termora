package app.termora.plugin.internal.ssh

import app.termora.SSHDFactory
import app.termora.SshdTarget
import app.termora.ssh.SshExtensions
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import kotlin.test.*

class SshSystemMonitorIntegrationTest {

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    private fun next(queue: LinkedBlockingQueue<SystemSnapshot>, predicate: (SystemSnapshot) -> Boolean): SystemSnapshot {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            val value = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (predicate(value)) return value
        }
        fail("Timed out waiting for system sampling")
    }

    private fun assertNoSamples(queue: LinkedBlockingQueue<SystemSnapshot>) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1200)
        while (System.nanoTime() < deadline) {
            val value = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
            assertEquals(0L, value.sampledAt)
        }
    }

    /**
     * 跨版本验证远端系统状态采集脚本对 CPU、内存、网络、磁盘与登录用户的解析，以及多订阅共享快照、总开关和重连行为。
     * 依次检查关开关静默、多订阅者收到同一 `SystemSnapshot` 对象、浮窗 `keepSampling` 保活、`stop()` 清空历史及重启后先建基线再采集，并确保全部回调运行在 EDT。
     */
    @TestFactory
    @DisplayName("系统监控-跨 OpenSSH 版本采集共享快照与开关订阅生命周期")
    fun testSystemSnapshotSampling(): List<DynamicTest> = SSHDFactory.dynamicTests { verifyMonitor(it) }

    private fun verifyMonitor(target: SshdTarget) {
        SSHDFactory.newContainer(target).use { container ->
            container.start()
            SshClient.setUpDefaultClient().use { client ->
                client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                client.start()
                client.connect("foo", container.host, container.getMappedPort(2222))
                    .verify(Duration.ofSeconds(10)).session.use { session ->
                            session.addPasswordIdentity("pass")
                            session.auth().verify(Duration.ofSeconds(10))
                            val monitor = SshSystemMonitor()
                            val first = LinkedBlockingQueue<SystemSnapshot>()
                            val second = LinkedBlockingQueue<SystemSnapshot>()
                            val callbacksOnEdt = AtomicBoolean(true)
                            lateinit var listener: app.termora.Disposable
                            lateinit var otherListener: app.termora.Disposable
                            SwingUtilities.invokeAndWait {
                                listener = monitor.subscribe({
                                    if (!SwingUtilities.isEventDispatchThread()) callbacksOnEdt.set(false)
                                    first.offer(it)
                                })
                                otherListener = monitor.subscribe({ second.offer(it) })
                            }
                            try {
                                monitor.setEnabled(false)
                                monitor.start(session)
                                first.clear()
                                assertNoSamples(first)

                                monitor.setEnabled(true)
                                val sampled = next(first) { it.state == "ready" }
                                assertNotNull(sampled.cpu)
                                assertTrue(sampled.memoryTotal!! > 0)
                                assertNotNull(sampled.networks)
                                assertNotNull(sampled.who)
                                assertTrue(sampled.df!!.contains("Filesystem"))
                                assertTrue(sampled.disks!!.isNotEmpty())
                                assertEquals("foo", sampled.username)
                                val shared = next(second) { it.sampledAt == sampled.sampledAt }
                                assertSame(sampled, shared)

                                monitor.setEnabled(false)
                                next(first) { it.state == "disconnected" }
                                first.clear()
                                assertNoSamples(first)

                                lateinit var details: app.termora.Disposable
                                SwingUtilities.invokeAndWait {
                                    details = monitor.subscribe({}, keepSampling = true)
                                }
                                next(first) { it.state == "ready" }
                                details.dispose()
                                next(first) { it.state == "disconnected" }
                                first.clear()
                                assertNoSamples(first)

                                monitor.setEnabled(true)
                                next(first) { it.state == "ready" }
                                monitor.stop()
                                val stopped = next(first) { it.state == "disconnected" }
                                assertTrue(stopped.history.isEmpty())
                                monitor.start(session)
                                val baseline = next(first) { it.sampledAt > 0 }
                                assertNull(baseline.cpu)
                                assertNull(baseline.networks)
                                assertTrue(baseline.history.isEmpty())
                                next(first) { it.state == "ready" }
                                assertTrue(callbacksOnEdt.get())
                            } finally {
                                listener.dispose()
                                otherListener.dispose()
                                monitor.dispose()
                            }
                    }
            }
        }
    }
}
