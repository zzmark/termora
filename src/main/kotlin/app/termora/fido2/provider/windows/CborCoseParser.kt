package app.termora.fido2.provider.windows

import app.termora.fido2.Fido2Algorithm
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin CBOR (RFC 8949), FIDO2/WebAuthn `attestationObject` / `authData` / COSE_Key
 * (RFC 8152), and ASN.1 DER ECDSA signature parser.
 *
 * Used by [WinWebAuthnProvider] (and reusable by other providers) to extract raw Ed25519 /
 * ECDSA P-256 public keys, credential IDs, authenticator flags, sign counters, and fixed-width
 * raw `r[32] || s[32]` ECDSA signatures without any external CBOR dependency.
 */
internal object CborCoseParser {

    private const val MAX_CBOR_DEPTH = 32
    private const val MAX_COLLECTION_ELEMENTS = 10_000
    private const val AUTH_DATA_MIN_LENGTH = 37
    private const val AUTH_DATA_FLAG_ATTESTED_CREDENTIAL = 0x40

    // RFC 8152 COSE_Key common parameters
    private const val COSE_KEY_KTY = 1L
    private const val COSE_KEY_ALG = 3L
    private const val COSE_KEY_CRV = -1L
    private const val COSE_KEY_X = -2L
    private const val COSE_KEY_Y = -3L

    private const val COSE_KTY_OKP = 1L
    private const val COSE_KTY_EC2 = 2L
    private const val COSE_CRV_P256 = 1L
    private const val COSE_CRV_ED25519 = 6L

    sealed interface CborValue {
        data class IntValue(val value: Long) : CborValue
        data class ByteString(val bytes: ByteArray) : CborValue {
            override fun equals(other: Any?): Boolean =
                this === other || (other is ByteString && bytes.contentEquals(other.bytes))

            override fun hashCode(): Int = bytes.contentHashCode()
        }

        data class TextString(val text: String) : CborValue
        data class ArrayValue(val items: List<CborValue>) : CborValue
        data class MapValue(val entries: Map<CborValue, CborValue>) : CborValue
        data class BoolValue(val value: Boolean) : CborValue
        data object NullValue : CborValue
        data class SimpleValue(val value: Int) : CborValue
        data class FloatValue(val value: Double) : CborValue
        data class TaggedValue(val tag: Long, val value: CborValue) : CborValue
    }

    data class ParsedAuthenticatorData(
        val rpIdHash: ByteArray,
        val flags: Byte,
        val signCount: Long,
        val aaguid: ByteArray? = null,
        val credentialId: ByteArray? = null,
        val algorithm: Fido2Algorithm? = null,
        val publicKeyRaw: ByteArray? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedAuthenticatorData) return false
            return rpIdHash.contentEquals(other.rpIdHash) &&
                flags == other.flags &&
                signCount == other.signCount &&
                (aaguid?.contentEquals(other.aaguid ?: return false) ?: (other.aaguid == null)) &&
                (credentialId?.contentEquals(other.credentialId ?: return false) ?: (other.credentialId == null)) &&
                algorithm == other.algorithm &&
                (publicKeyRaw?.contentEquals(other.publicKeyRaw ?: return false) ?: (other.publicKeyRaw == null))
        }

        override fun hashCode(): Int {
            var result = rpIdHash.contentHashCode()
            result = 31 * result + flags.hashCode()
            result = 31 * result + signCount.hashCode()
            result = 31 * result + (aaguid?.contentHashCode() ?: 0)
            result = 31 * result + (credentialId?.contentHashCode() ?: 0)
            result = 31 * result + (algorithm?.hashCode() ?: 0)
            result = 31 * result + (publicKeyRaw?.contentHashCode() ?: 0)
            return result
        }
    }

    data class ParsedCoseKey(
        val algorithm: Fido2Algorithm,
        val publicKeyRaw: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            this === other || (other is ParsedCoseKey && algorithm == other.algorithm && publicKeyRaw.contentEquals(other.publicKeyRaw))

        override fun hashCode(): Int = 31 * algorithm.hashCode() + publicKeyRaw.contentHashCode()
    }

    /**
     * Decodes a single CBOR item from [data] starting at [offset], returning the decoded value
     * along with the byte offset immediately following the item.
     */
    fun decodeCborItem(data: ByteArray, offset: Int = 0): Pair<CborValue, Int> {
        val reader = CborReader(data, offset)
        val value = reader.readValue(depth = 0)
        return value to reader.position
    }

    /**
     * Decodes a complete CBOR buffer, failing if trailing bytes remain.
     */
    fun decodeCborExact(data: ByteArray): CborValue {
        val (value, endOffset) = decodeCborItem(data, 0)
        require(endOffset == data.size) {
            "Unexpected trailing bytes after CBOR value: consumed $endOffset of ${data.size} bytes"
        }
        return value
    }

    /**
     * Extracts `authData` from a CBOR-encoded WebAuthn `attestationObject` and parses it.
     */
    fun parseAttestationObject(attestationObject: ByteArray): ParsedAuthenticatorData {
        val root = decodeCborExact(attestationObject)
        require(root is CborValue.MapValue) {
            "Expected CBOR map for attestationObject, got ${root::class.simpleName}"
        }
        val authDataVal = root.entries[CborValue.TextString("authData")]
        require(authDataVal is CborValue.ByteString) {
            "attestationObject missing byte-string 'authData' entry"
        }
        return parseAuthenticatorData(authDataVal.bytes)
    }

    /**
     * Parses raw WebAuthn `authenticatorData` bytes.
     *
     * Layout (WebAuthn Section 6.1):
     * - `[0..31]`: `rpIdHash` (32 bytes)
     * - `[32]`: `flags` (1 byte)
     * - `[33..36]`: `signCount` (4-byte big-endian unsigned uint32)
     * - If AT flag (`0x40`) is set:
     *   - `[37..52]`: `aaguid` (16 bytes)
     *   - `[53..54]`: `credentialIdLength` (2-byte big-endian unsigned uint16)
     *   - `[55 .. 55 + credIdLen - 1]`: `credentialId`
     *   - `[55 + credIdLen ..]`: COSE_Key CBOR map (optionally followed by CBOR extensions)
     */
    fun parseAuthenticatorData(authData: ByteArray): ParsedAuthenticatorData {
        require(authData.size >= AUTH_DATA_MIN_LENGTH) {
            "Authenticator data too short: expected at least $AUTH_DATA_MIN_LENGTH bytes, got ${authData.size}"
        }

        val rpIdHash = authData.copyOfRange(0, 32)
        val flags = authData[32]
        val signCount = ((authData[33].toLong() and 0xFF) shl 24) or
            ((authData[34].toLong() and 0xFF) shl 16) or
            ((authData[35].toLong() and 0xFF) shl 8) or
            (authData[36].toLong() and 0xFF)

        val hasAttestedData = (flags.toInt() and AUTH_DATA_FLAG_ATTESTED_CREDENTIAL) != 0
        if (!hasAttestedData) {
            return ParsedAuthenticatorData(
                rpIdHash = rpIdHash,
                flags = flags,
                signCount = signCount,
            )
        }

        require(authData.size >= 55) {
            "Attested credential data truncated: expected at least 55 bytes, got ${authData.size}"
        }
        val aaguid = authData.copyOfRange(37, 53)
        val credIdLen = ((authData[53].toInt() and 0xFF) shl 8) or (authData[54].toInt() and 0xFF)
        val credIdEnd = 55 + credIdLen
        require(credIdEnd <= authData.size) {
            "Credential ID length ($credIdLen) exceeds authenticator data size (${authData.size})"
        }
        val credentialId = authData.copyOfRange(55, credIdEnd)
        require(credIdEnd < authData.size) {
            "Authenticator data missing COSE public key after credential ID"
        }

        val (coseKeyValue, _) = decodeCborItem(authData, credIdEnd)
        val parsedKey = parseCosePublicKey(coseKeyValue)

        return ParsedAuthenticatorData(
            rpIdHash = rpIdHash,
            flags = flags,
            signCount = signCount,
            aaguid = aaguid,
            credentialId = credentialId,
            algorithm = parsedKey.algorithm,
            publicKeyRaw = parsedKey.publicKeyRaw,
        )
    }

    /**
     * Extracts raw public key bytes from a decoded RFC 8152 `COSE_Key` CBOR map:
     * - Ed25519 (`kty=1 (OKP)`, `alg=-8`, `crv=6`): 32-byte raw `x` coordinate.
     * - ECDSA P-256 (`kty=2 (EC2)`, `alg=-7`, `crv=1`): 65-byte SEC1 uncompressed `0x04 || x[32] || y[32]`.
     */
    fun parseCosePublicKey(cborValue: CborValue): ParsedCoseKey {
        require(cborValue is CborValue.MapValue) {
            "Expected CBOR map for COSE_Key, got ${cborValue::class.simpleName}"
        }
        val map = cborValue.entries
        val kty = map.requireInt(COSE_KEY_KTY, "kty")
        val alg = map.requireInt(COSE_KEY_ALG, "alg")
        val crv = map.requireInt(COSE_KEY_CRV, "crv")

        return when {
            kty == COSE_KTY_OKP && alg == Fido2Algorithm.ED25519.coseAlg.toLong() -> {
                require(crv == COSE_CRV_ED25519) {
                    "Unsupported OKP curve $crv for Ed25519 (expected $COSE_CRV_ED25519)"
                }
                val x = map.requireBytes(COSE_KEY_X, "x")
                require(x.size == 32) {
                    "Invalid Ed25519 public key length: expected 32 bytes, got ${x.size}"
                }
                ParsedCoseKey(Fido2Algorithm.ED25519, x.copyOf())
            }

            kty == COSE_KTY_EC2 && alg == Fido2Algorithm.ECDSA_P256.coseAlg.toLong() -> {
                require(crv == COSE_CRV_P256) {
                    "Unsupported EC2 curve $crv for ECDSA P-256 (expected $COSE_CRV_P256)"
                }
                val x = toFixed32Unsigned(map.requireBytes(COSE_KEY_X, "x"), "ECDSA P-256 x")
                val y = toFixed32Unsigned(map.requireBytes(COSE_KEY_Y, "y"), "ECDSA P-256 y")
                val uncompressed = ByteArray(65)
                uncompressed[0] = 0x04
                x.copyInto(uncompressed, destinationOffset = 1)
                y.copyInto(uncompressed, destinationOffset = 33)
                ParsedCoseKey(Fido2Algorithm.ECDSA_P256, uncompressed)
            }

            else -> throw IllegalArgumentException("Unsupported COSE key parameters: kty=$kty, alg=$alg, crv=$crv")
        }
    }

    /**
     * Parses an ASN.1 DER encoded ECDSA signature (`SEQUENCE { INTEGER r, INTEGER s }`) into
     * fixed 32-byte big-endian unsigned `(r, s)` coordinate arrays suitable for P-256.
     */
    fun parseDerEcdsaSignature(der: ByteArray): Pair<ByteArray, ByteArray> {
        require(der.size >= 8) { "DER ECDSA signature too short: ${der.size} bytes" }
        var pos = 0

        require(der[pos++].toInt() == 0x30) {
            "Expected ASN.1 SEQUENCE tag (0x30), got 0x${(der[0].toInt() and 0xFF).toString(16)}"
        }
        val (seqLen, afterSeqLen) = readDerLength(der, pos)
        pos = afterSeqLen
        require(pos + seqLen == der.size) {
            "DER SEQUENCE length mismatch: header declares $seqLen bytes from offset $pos, total=${der.size}"
        }

        val (rBytes, afterR) = readDerPositiveInteger(der, pos, "r")
        pos = afterR
        val (sBytes, afterS) = readDerPositiveInteger(der, pos, "s")
        pos = afterS

        require(pos == der.size) {
            "Unexpected trailing bytes inside DER ECDSA SEQUENCE: consumed $pos of ${der.size}"
        }

        return toFixed32Unsigned(rBytes, "ECDSA r") to toFixed32Unsigned(sBytes, "ECDSA s")
    }

    /**
     * Converts an ASN.1 DER encoded ECDSA P-256 signature into a fixed 64-byte raw IEEE P1363
     * signature (`r[32] || s[32]`).
     */
    fun derEcdsaToRaw64(der: ByteArray): ByteArray {
        val (r, s) = parseDerEcdsaSignature(der)
        val out = ByteArray(64)
        r.copyInto(out, destinationOffset = 0)
        s.copyInto(out, destinationOffset = 32)
        return out
    }

    private fun readDerLength(data: ByteArray, offset: Int): Pair<Int, Int> {
        require(offset < data.size) { "Truncated DER length at offset $offset" }
        val first = data[offset].toInt() and 0xFF
        if (first < 0x80) {
            return first to (offset + 1)
        }
        val numBytes = first and 0x7F
        require(numBytes in 1..2) {
            "Unsupported DER length byte count: $numBytes (indefinite or oversized)"
        }
        require(offset + 1 + numBytes <= data.size) { "Truncated DER multi-byte length" }
        var length = 0
        for (i in 0 until numBytes) {
            length = (length shl 8) or (data[offset + 1 + i].toInt() and 0xFF)
        }
        require(length >= 0x80) { "Non-canonical DER length encoding ($length)" }
        return length to (offset + 1 + numBytes)
    }

    private fun readDerPositiveInteger(data: ByteArray, offset: Int, name: String): Pair<ByteArray, Int> {
        require(offset < data.size) { "Truncated DER INTEGER for $name" }
        val tag = data[offset].toInt() and 0xFF
        require(tag == 0x02) { "Expected ASN.1 INTEGER tag (0x02) for $name, got 0x${tag.toString(16)}" }
        val (len, contentStart) = readDerLength(data, offset + 1)
        require(len > 0 && contentStart + len <= data.size) {
            "Invalid DER INTEGER length $len for $name"
        }
        val raw = data.copyOfRange(contentStart, contentStart + len)
        // DER integers are signed two's complement; ECDSA r and s must be strictly positive.
        require((raw[0].toInt() and 0x80) == 0) {
            "DER INTEGER $name is negative (sign bit set without leading 0x00)"
        }
        if (raw.size > 1 && raw[0] == 0.toByte() && (raw[1].toInt() and 0x80) == 0) {
            throw IllegalArgumentException("Non-canonical leading zero in DER INTEGER $name")
        }
        val stripped = if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        val bigInt = BigInteger(1, stripped)
        require(bigInt.signum() > 0) { "ECDSA signature scalar $name must be positive" }
        return stripped to (contentStart + len)
    }

    private fun toFixed32Unsigned(bytes: ByteArray, label: String): ByteArray {
        require(bytes.isNotEmpty() && bytes.size <= 32) {
            "Invalid $label length: expected 1..32 bytes, got ${bytes.size}"
        }
        if (bytes.size == 32) return bytes.copyOf()
        val padded = ByteArray(32)
        bytes.copyInto(padded, destinationOffset = 32 - bytes.size)
        return padded
    }

    private fun Map<CborValue, CborValue>.requireInt(key: Long, name: String): Long {
        val value = this[CborValue.IntValue(key)]
            ?: throw IllegalArgumentException("COSE_Key missing required integer field $name ($key)")
        require(value is CborValue.IntValue) {
            "COSE_Key field $name ($key) expected integer, got ${value::class.simpleName}"
        }
        return value.value
    }

    private fun Map<CborValue, CborValue>.requireBytes(key: Long, name: String): ByteArray {
        val value = this[CborValue.IntValue(key)]
            ?: throw IllegalArgumentException("COSE_Key missing required byte-string field $name ($key)")
        require(value is CborValue.ByteString) {
            "COSE_Key field $name ($key) expected byte string, got ${value::class.simpleName}"
        }
        return value.bytes
    }

    private class CborReader(
        private val data: ByteArray,
        startOffset: Int,
    ) {
        var position: Int = startOffset
            private set

        fun readValue(depth: Int): CborValue {
            require(depth <= MAX_CBOR_DEPTH) { "CBOR nesting depth exceeded limit ($MAX_CBOR_DEPTH)" }
            require(position < data.size) { "Unexpected end of CBOR input at offset $position" }

            val initial = data[position++].toInt() and 0xFF
            val majorType = initial ushr 5
            val additional = initial and 0x1F

            return when (majorType) {
                0 -> CborValue.IntValue(readUnsignedArgument(additional))
                1 -> {
                    val arg = readUnsignedArgument(additional)
                    CborValue.IntValue(-1L - arg)
                }

                2 -> readByteString(additional)
                3 -> readTextString(additional)
                4 -> readArray(additional, depth)
                5 -> readMap(additional, depth)
                6 -> {
                    val tag = readUnsignedArgument(additional)
                    val inner = readValue(depth + 1)
                    CborValue.TaggedValue(tag, inner)
                }

                7 -> readSimpleOrFloat(additional)
                else -> throw IllegalArgumentException("Invalid CBOR major type: $majorType")
            }
        }

        private fun readUnsignedArgument(additional: Int): Long {
            return when {
                additional < 24 -> additional.toLong()
                additional == 24 -> readUByte().toLong()
                additional == 25 -> {
                    val b0 = readUByte().toLong()
                    val b1 = readUByte().toLong()
                    (b0 shl 8) or b1
                }

                additional == 26 -> {
                    var v = 0L
                    repeat(4) { v = (v shl 8) or readUByte().toLong() }
                    v
                }

                additional == 27 -> {
                    var v = 0L
                    repeat(8) { v = (v shl 8) or readUByte().toLong() }
                    require(v >= 0L) { "CBOR uint64 exceeds signed Long range" }
                    v
                }

                else -> throw IllegalArgumentException("Invalid CBOR additional info $additional for integer argument")
            }
        }

        private fun readLengthInt(additional: Int, label: String): Int {
            val len = readUnsignedArgument(additional)
            require(len in 0L..Int.MAX_VALUE.toLong()) { "CBOR $label length out of range: $len" }
            val intLen = len.toInt()
            require(intLen <= data.size - position) {
                "CBOR $label length ($intLen) exceeds remaining bytes (${data.size - position})"
            }
            return intLen
        }

        private fun readByteString(additional: Int): CborValue.ByteString {
            if (additional == 31) {
                val out = ByteArrayOutputStream()
                while (!consumeBreakIfPresent()) {
                    require(position < data.size) { "Unterminated indefinite CBOR byte string" }
                    val chunkHeader = data[position++].toInt() and 0xFF
                    require((chunkHeader ushr 5) == 2 && (chunkHeader and 0x1F) != 31) {
                        "Invalid chunk inside indefinite CBOR byte string"
                    }
                    val len = readLengthInt(chunkHeader and 0x1F, "byte string chunk")
                    out.write(data, position, len)
                    position += len
                }
                return CborValue.ByteString(out.toByteArray())
            }
            val len = readLengthInt(additional, "byte string")
            val bytes = data.copyOfRange(position, position + len)
            position += len
            return CborValue.ByteString(bytes)
        }

        private fun readTextString(additional: Int): CborValue.TextString {
            if (additional == 31) {
                val sb = StringBuilder()
                while (!consumeBreakIfPresent()) {
                    require(position < data.size) { "Unterminated indefinite CBOR text string" }
                    val chunkHeader = data[position++].toInt() and 0xFF
                    require((chunkHeader ushr 5) == 3 && (chunkHeader and 0x1F) != 31) {
                        "Invalid chunk inside indefinite CBOR text string"
                    }
                    val len = readLengthInt(chunkHeader and 0x1F, "text string chunk")
                    sb.append(String(data, position, len, StandardCharsets.UTF_8))
                    position += len
                }
                return CborValue.TextString(sb.toString())
            }
            val len = readLengthInt(additional, "text string")
            val text = String(data, position, len, StandardCharsets.UTF_8)
            position += len
            return CborValue.TextString(text)
        }

        private fun readArray(additional: Int, depth: Int): CborValue.ArrayValue {
            val items = mutableListOf<CborValue>()
            if (additional == 31) {
                while (!consumeBreakIfPresent()) {
                    require(items.size < MAX_COLLECTION_ELEMENTS) { "CBOR array exceeds element limit" }
                    items.add(readValue(depth + 1))
                }
                return CborValue.ArrayValue(items)
            }
            val count = readUnsignedArgument(additional)
            require(count in 0L..MAX_COLLECTION_ELEMENTS.toLong()) {
                "CBOR array count out of range: $count"
            }
            repeat(count.toInt()) {
                items.add(readValue(depth + 1))
            }
            return CborValue.ArrayValue(items)
        }

        private fun readMap(additional: Int, depth: Int): CborValue.MapValue {
            val entries = LinkedHashMap<CborValue, CborValue>()
            if (additional == 31) {
                while (!consumeBreakIfPresent()) {
                    require(entries.size < MAX_COLLECTION_ELEMENTS) { "CBOR map exceeds entry limit" }
                    val k = readValue(depth + 1)
                    val v = readValue(depth + 1)
                    entries[k] = v
                }
                return CborValue.MapValue(entries)
            }
            val count = readUnsignedArgument(additional)
            require(count in 0L..MAX_COLLECTION_ELEMENTS.toLong()) {
                "CBOR map count out of range: $count"
            }
            repeat(count.toInt()) {
                val k = readValue(depth + 1)
                val v = readValue(depth + 1)
                entries[k] = v
            }
            return CborValue.MapValue(entries)
        }

        private fun readSimpleOrFloat(additional: Int): CborValue {
            return when {
                additional == 20 -> CborValue.BoolValue(false)
                additional == 21 -> CborValue.BoolValue(true)
                additional == 22 || additional == 23 -> CborValue.NullValue
                additional < 20 -> CborValue.SimpleValue(additional)
                additional == 24 -> CborValue.SimpleValue(readUByte())
                additional == 25 -> {
                    val halfBits = (readUByte() shl 8) or readUByte()
                    CborValue.FloatValue(decodeHalfFloat(halfBits))
                }

                additional == 26 -> {
                    var bits = 0
                    repeat(4) { bits = (bits shl 8) or readUByte() }
                    CborValue.FloatValue(java.lang.Float.intBitsToFloat(bits).toDouble())
                }

                additional == 27 -> {
                    var bits = 0L
                    repeat(8) { bits = (bits shl 8) or readUByte().toLong() }
                    CborValue.FloatValue(java.lang.Double.longBitsToDouble(bits))
                }

                else -> throw IllegalArgumentException("Unexpected CBOR simple/break code: $additional")
            }
        }

        private fun consumeBreakIfPresent(): Boolean {
            if (position < data.size && (data[position].toInt() and 0xFF) == 0xFF) {
                position++
                return true
            }
            return false
        }

        private fun readUByte(): Int {
            require(position < data.size) { "Unexpected end of CBOR input at offset $position" }
            return data[position++].toInt() and 0xFF
        }

        private fun decodeHalfFloat(bits: Int): Double {
            val sign = if ((bits and 0x8000) != 0) -1.0 else 1.0
            val exp = (bits ushr 10) and 0x1F
            val mant = bits and 0x03FF
            return when (exp) {
                0 -> sign * Math.scalb(mant.toDouble(), -24)
                31 -> if (mant == 0) sign * Double.POSITIVE_INFINITY else Double.NaN
                else -> sign * Math.scalb((mant + 1024).toDouble(), exp - 25)
            }
        }
    }
}
