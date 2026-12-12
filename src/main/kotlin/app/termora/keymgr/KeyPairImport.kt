package app.termora.keymgr

import app.termora.fido2.Fido2Algorithm
import app.termora.fido2.Fido2Source
import app.termora.randomUUID
import app.termora.ssh.mldsa.MlDsa44Ed25519
import app.termora.ssh.mldsa.MlDsa44Ed25519PrivateKey
import app.termora.ssh.sk.SshSkKeys
import app.termora.ssh.sk.SshSkPrivateKey
import com.formdev.flatlaf.util.SystemInfo
import org.apache.commons.codec.binary.Base64
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.u2f.SecurityKeyPublicKey
import org.apache.sshd.common.keyprovider.KeyPairProvider
import java.math.BigInteger
import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import org.bouncycastle.math.ec.ECCurve as BcECCurve

/**
 * 返回指定 `OhKeyPair` 安全密钥类型在当前平台可选择的 [Fido2Source] 列表（默认外置安全密钥排首位）。
 */
internal fun importableSkSourcesFor(
    ohKeyPairType: String,
    isWindows: Boolean = SystemInfo.isWindows,
    isMacOS: Boolean = SystemInfo.isMacOS,
): List<Fido2Source> = when (ohKeyPairType) {
    OhKeyPair.TYPE_ECDSA_SK -> buildList {
        add(Fido2Source.EXTERNAL_USB)
        if (isWindows) add(Fido2Source.WINDOWS_HELLO)
        if (isMacOS) add(Fido2Source.MAC_SECURE_ENCLAVE)
    }

    OhKeyPair.TYPE_ED25519_SK -> listOf(Fido2Source.EXTERNAL_USB)
    else -> emptyList()
}

/**
 * 将校验后的导入密钥对直接构造为 `OhKeyPair` 模型，避免受界面控件旧选项干扰。
 */
internal fun createImportedOhKeyPair(
    keyPair: KeyPair,
    name: String,
    remark: String,
    skSource: Fido2Source? = null,
): OhKeyPair {
    val keyType = KeyUtils.getKeyType(keyPair)
    val ohKeyPairType = when (keyType) {
        KeyPairProvider.SSH_RSA -> OhKeyPair.TYPE_RSA
        KeyPairProvider.SSH_ED25519 -> OhKeyPair.TYPE_ED25519
        MlDsa44Ed25519.KEY_TYPE -> OhKeyPair.TYPE_MLDSA44_ED25519
        KeyPairProvider.ECDSA_SHA2_NISTP256 -> OhKeyPair.TYPE_ECDSA_SHA2_NISTP256
        KeyPairProvider.ECDSA_SHA2_NISTP384 -> OhKeyPair.TYPE_ECDSA_SHA2_NISTP384
        KeyPairProvider.ECDSA_SHA2_NISTP521 -> OhKeyPair.TYPE_ECDSA_SHA2_NISTP521
        SshSkKeys.KEY_TYPE_ED25519_SK -> OhKeyPair.TYPE_ED25519_SK
        SshSkKeys.KEY_TYPE_ECDSA_SK -> OhKeyPair.TYPE_ECDSA_SK
        else -> throw UnsupportedOperationException("Key type:${keyType}. Only RSA/ED25519/ECDSA/MLDSA44-ED25519/ED25519-SK/ECDSA-SK keys are supported.")
    }

    validateImportedKeyPair(keyPair)

    val skPrivate = keyPair.private as? SshSkPrivateKey
    if (skPrivate != null) {
        val effectiveKeyPair = if (skSource != null) {
            if (skPrivate.algorithmType == Fido2Algorithm.ED25519 && skSource != Fido2Source.EXTERNAL_USB) {
                throw InvalidKeyException("ED25519-SK only supports EXTERNAL_USB security key source")
            }
            KeyPair(keyPair.public, skPrivate.withSource(skSource))
        } else {
            keyPair
        }
        return SshSkKeys.encodeOhKeyPair(
            keyPair = effectiveKeyPair,
            name = name,
            remark = remark,
        )
    }

    return OhKeyPair(
        name = name,
        remark = remark,
        privateKey = Base64.encodeBase64String(keyPair.private.encoded),
        publicKey = Base64.encodeBase64String(keyPair.public.encoded),
        sort = System.currentTimeMillis(),
        type = ohKeyPairType,
        id = randomUUID(),
        length = KeyUtils.getKeySize(keyPair.private),
    )
}

/**
 * 校验导入的密钥对中私钥与公钥是否匹配，防止 OpenSSH 私钥文件中外层公钥与内层私钥不配对。
 */
internal fun validateImportedKeyPair(keyPair: KeyPair) {
    val publicKey = keyPair.public
        ?: throw InvalidKeyException("Imported key pair does not contain a public key")
    val privateKey = keyPair.private
        ?: throw InvalidKeyException("Imported key pair does not contain a private key")
    if (privateKey is SshSkPrivateKey) {
        val skPublicKey = publicKey as? SecurityKeyPublicKey<*>
            ?: throw InvalidKeyException("Private key does not match public key")
        if (skPublicKey.keyType != privateKey.keyType) {
            throw InvalidKeyException("Private key does not match public key")
        }
        if (privateKey.application.isBlank()) {
            throw InvalidKeyException("Security key application must not be blank")
        }
        if (privateKey.keyHandle.isEmpty()) {
            throw InvalidKeyException("Security key handle must not be empty")
        }
        if (skPublicKey.appName != privateKey.application ||
            !KeyUtils.compareKeys(skPublicKey.delegatePublicKey, privateKey.publicKey.delegatePublicKey)
        ) {
            throw InvalidKeyException("Private key does not match public key")
        }
        return
    }
    if (privateKey is MlDsa44Ed25519PrivateKey) {
        val expected = privateKey.derivePublicKey()
        if (expected != publicKey) {
            throw InvalidKeyException("Private key does not match public key")
        }
        return
    }

    if (privateKey is ECPrivateKey) {
        if (publicKey !is ECPublicKey) {
            throw InvalidKeyException("Private key does not match public key")
        }
        val prvParams = privateKey.params
        val pubParams = publicKey.params
        val prvField = prvParams.curve.field as? ECFieldFp
            ?: throw InvalidKeyException("Unsupported EC field")
        val pubField = pubParams.curve.field as? ECFieldFp
            ?: throw InvalidKeyException("Private key does not match public key")
        if (prvField.p != pubField.p ||
            prvParams.curve.a != pubParams.curve.a ||
            prvParams.curve.b != pubParams.curve.b ||
            prvParams.order != pubParams.order ||
            prvParams.cofactor != pubParams.cofactor ||
            prvParams.generator != pubParams.generator
        ) {
            throw InvalidKeyException("Private key does not match public key")
        }
        val bcCurve = BcECCurve.Fp(
            prvField.p,
            prvParams.curve.a,
            prvParams.curve.b,
            prvParams.order,
            BigInteger.valueOf(prvParams.cofactor.toLong()),
        )
        val generator = bcCurve.createPoint(prvParams.generator.affineX, prvParams.generator.affineY)
        val expectedPoint = generator.multiply(privateKey.s).normalize()
        if (expectedPoint.isInfinity ||
            expectedPoint.affineXCoord.toBigInteger() != publicKey.w.affineX ||
            expectedPoint.affineYCoord.toBigInteger() != publicKey.w.affineY
        ) {
            throw InvalidKeyException("Private key does not match public key")
        }
        return
    }

    val recovered = KeyUtils.recoverPublicKey(privateKey)
        ?: throw InvalidKeyException("Unable to verify private/public key pair for ${privateKey.algorithm}")
    if (!KeyUtils.compareKeys(recovered, publicKey)) {
        throw InvalidKeyException("Private key does not match public key")
    }
}
