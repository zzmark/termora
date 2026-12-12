package app.termora.ssh

import app.termora.ssh.mldsa.registerMlDsa44Ed25519

/**
 * 统一注册内置 SSH 扩展算法与编解码器（如 `ssh-mldsa44-ed25519`）。
 */
object SshExtensions {
    @Volatile
    private var registered = false

    @Synchronized
    fun register() {
        if (registered) return
        registerMlDsa44Ed25519()
        registered = true
    }
}
