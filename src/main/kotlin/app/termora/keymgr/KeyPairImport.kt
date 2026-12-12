package app.termora.keymgr

import app.termora.randomUUID
import app.termora.ssh.mldsa.MlDsa44Ed25519
import app.termora.ssh.mldsa.MlDsa44Ed25519PrivateKey
import org.apache.commons.codec.binary.Base64
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.keyprovider.KeyPairProvider
import java.math.BigInteger
import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import org.bouncycastle.math.ec.ECCurve as BcECCurve

/**
 * 将校验后的导入密钥对直接构造为 `OhKeyPair` 模型，避免受界面控件旧选项干扰。
 */
internal fun createImportedOhKeyPair(keyPair: KeyPair, name: String, remark: String): OhKeyPair {
    val keyType = KeyUtils.getKeyType(keyPair)
    val ohKeyPairType = when (keyType) {
        KeyPairProvider.SSH_RSA -> OhKeyPair.TYPE_RSA
        KeyPairProvider.SSH_ED25519 -> OhKeyPair.TYPE_ED25519
        MlDsa44Ed25519.KEY_TYPE -> OhKeyPair.TYPE_MLDSA44_ED25519
        KeyPairProvider.ECDSA_SHA2_NISTP256 -> OhKeyPair.TYPE_ECDSA_SHA2_NISTP256
        KeyPairProvider.ECDSA_SHA2_NISTP384 -> OhKeyPair.TYPE_ECDSA_SHA2_NISTP384
        KeyPairProvider.ECDSA_SHA2_NISTP521 -> OhKeyPair.TYPE_ECDSA_SHA2_NISTP521
        else -> throw UnsupportedOperationException("Key type:${keyType}. Only RSA/ED25519/ECDSA/MLDSA44-ED25519 keys are supported.")
    }

    validateImportedKeyPair(keyPair)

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
