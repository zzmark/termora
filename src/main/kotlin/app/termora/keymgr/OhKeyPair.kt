package app.termora.keymgr

import kotlinx.serialization.Serializable

@Serializable
data class OhKeyPair(
    val id: String,
    // base64
    val publicKey: String,
    // base64
    val privateKey: String,
    // RSA、ED25519、ECDSA-SHA2-NISTP256/384/521、MLDSA44-ED25519、ED25519-SK、ECDSA-SK
    val type: String,
    val name: String,
    val remark: String,
    val length: Int,
    val sort: Long,
    val updateDate: Long = System.currentTimeMillis(),
) {
    companion object {
        const val TYPE_RSA = "RSA"
        const val TYPE_ED25519 = "ED25519"
        const val TYPE_ECDSA_SHA2_NISTP256 = "ECDSA-SHA2-NISTP256"
        const val TYPE_ECDSA_SHA2_NISTP384 = "ECDSA-SHA2-NISTP384"
        const val TYPE_ECDSA_SHA2_NISTP521 = "ECDSA-SHA2-NISTP521"
        const val TYPE_MLDSA44_ED25519 = "MLDSA44-ED25519"
        const val TYPE_ED25519_SK = "ED25519-SK"
        const val TYPE_ECDSA_SK = "ECDSA-SK"

        val empty = OhKeyPair(String(), String(), String(), String(), String(), String(), 0, 0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as OhKeyPair

        return id == other.id
    }

    override fun hashCode(): Int {
        return id.hashCode()
    }


}