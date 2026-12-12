package app.termora.ssh

import app.termora.ssh.mldsa.registerMlDsa44Ed25519
import app.termora.ssh.sk.registerFido2Ssh

/**
 * 统一注册内置 SSH 扩展算法与编解码器（如 `ssh-mldsa44-ed25519`、FIDO2 `sk-*` 安全密钥）。
 */
object SshExtensions {
    @Volatile
    private var registered = false

    @Synchronized
    fun register() {
        if (registered) return
        registerMlDsa44Ed25519()
        registerFido2Ssh()
        registered = true
    }
}
