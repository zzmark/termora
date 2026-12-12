package app.termora.ssh.sk

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.apache.sshd.common.config.keys.u2f.SecurityKeyPublicKey
import java.security.Key
import java.util.function.ToIntFunction

private val skKeySizeResolver = ToIntFunction<Key> { key ->
    if (key is SshSkPrivateKey || key is SecurityKeyPublicKey<*>) {
        SshSkKeys.KEY_SIZE_BITS
    } else {
        -1
    }
}

@Volatile
private var skRegistered = false

/**
 * 幂等注册 OpenSSH FIDO2 安全密钥（`sk-ssh-ed25519@openssh.com`、`sk-ecdsa-sha2-nistp256@openssh.com`）
 * 的私/公钥编解码器与密钥位数解析器。
 *
 * 仅允许由 [app.termora.ssh.SshExtensions.register] 调用。
 */
@Synchronized
internal fun registerFido2Ssh() {
    if (skRegistered) return
    KeyUtils.registerPublicKeyEntryDecoder(SkEd25519PublicKeyDecoderAdapter)
    KeyUtils.registerPublicKeyEntryDecoder(SkEcdsaPublicKeyDecoderAdapter)
    KeyUtils.registerKeySizeResolver(skKeySizeResolver)
    OpenSSHKeyPairResourceParser.registerPrivateKeyEntryDecoder(SkEd25519PrivateKeyDecoder)
    OpenSSHKeyPairResourceParser.registerPrivateKeyEntryDecoder(SkEcdsaPrivateKeyDecoder)
    skRegistered = true
}
