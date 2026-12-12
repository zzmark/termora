package app.termora.transfer.internal.sftp

import app.termora.SSHDFactory
import app.termora.SshdTarget
import app.termora.plugin.internal.ssh.SshClients
import app.termora.ssh.SshExtensions
import org.apache.sshd.sftp.client.impl.DefaultSftpClientFactory
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import kotlin.test.assertTrue

class SFTPIntegrationTest {

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 遍历 `src/test/resources/sshd/{name}/Dockerfile` 各版本容器，验证 SSH 会话能正常挂载 SFTP 文件系统并列出远端根目录。
     */
    @TestFactory
    @DisplayName("SFTP 传输-跨 OpenSSH 版本建立 SFTP 会话并列举根目录")
    fun testListRootDirectory(): List<DynamicTest> = SSHDFactory.dynamicTests { verifySftp(it) }

    private fun verifySftp(target: SshdTarget) {
        SSHDFactory.withContainer(target) { _, host ->
            val client = SshClients.openClient(host)
            try {
                val session = SshClients.openSession(host, client)
                try {
                    assertTrue(session.isOpen)
                    DefaultSftpClientFactory.INSTANCE.createSftpFileSystem(session).use { fileSystem ->
                        val entries = Files.list(fileSystem.rootDirectories.first()).use { it.toList() }
                        assertTrue(entries.isNotEmpty())
                    }
                } finally {
                    session.close(true)
                }
            } finally {
                client.close()
            }
        }
    }
}
