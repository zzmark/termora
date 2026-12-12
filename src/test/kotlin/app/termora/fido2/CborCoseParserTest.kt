package app.termora.fido2

import app.termora.fido2.provider.windows.CborCoseParser
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CborCoseParserTest {

    @Test
    fun `decodes primitive and nested CBOR types`() {
        // Map of 5 entries:
        //  1: 1000 (uint16)
        // -1: -257 (neg int)
        // "ok": true
        // "nil": null
        // "arr": [0, h'0102']
        val cbor = cborMap(
            cborInt(1) to cborInt(1000),
            cborInt(-1) to cborInt(-257),
            cborText("ok") to byteArrayOf(0xF5.toByte()),
            cborText("nil") to byteArrayOf(0xF6.toByte()),
            cborText("arr") to cborArray(cborInt(0), cborBytes(byteArrayOf(1, 2))),
        )

        val decoded = CborCoseParser.decodeCborExact(cbor) as CborCoseParser.CborValue.MapValue
        assertEquals(CborCoseParser.CborValue.IntValue(1000), decoded.entries[CborCoseParser.CborValue.IntValue(1)])
        assertEquals(CborCoseParser.CborValue.IntValue(-257), decoded.entries[CborCoseParser.CborValue.IntValue(-1)])
        assertEquals(CborCoseParser.CborValue.BoolValue(true), decoded.entries[CborCoseParser.CborValue.TextString("ok")])
        assertEquals(CborCoseParser.CborValue.NullValue, decoded.entries[CborCoseParser.CborValue.TextString("nil")])
        val arr = decoded.entries[CborCoseParser.CborValue.TextString("arr")] as CborCoseParser.CborValue.ArrayValue
        assertEquals(2, arr.items.size)
        assertContentEquals(byteArrayOf(1, 2), (arr.items[1] as CborCoseParser.CborValue.ByteString).bytes)
    }

    @Test
    fun `rejects trailing bytes in decodeCborExact and malformed lengths`() {
        assertFailsWith<IllegalArgumentException> {
            CborCoseParser.decodeCborExact(byteArrayOf(0x01, 0x02))
        }
        // Byte string declaring 100 bytes with only 2 present
        assertFailsWith<IllegalArgumentException> {
            CborCoseParser.decodeCborExact(byteArrayOf(0x58, 100, 0x01, 0x02))
        }
    }

    @Test
    fun `parses Ed25519 COSE key inside attestationObject and ignores trailing extensions`() {
        val rpIdHash = ByteArray(32) { (it + 1).toByte() }
        val aaguid = ByteArray(16) { 0xAA.toByte() }
        val credId = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50)
        val ed25519Pub = ByteArray(32) { (0xA0 + it).toByte() }

        val coseKey = cborEd25519Key(ed25519Pub)
        val trailingExtension = cborMap(cborText("credProtect") to cborInt(2))
        // Flags: UP (0x01) | AT (0x40) | ED (0x80) = 0xC1
        val authData = buildAuthData(
            rpIdHash = rpIdHash,
            flags = 0xC1.toByte(),
            signCount = 0x8000_0042L,
            aaguid = aaguid,
            credId = credId,
            coseKey = coseKey,
            extensions = trailingExtension,
        )
        val attestationObject = cborMap(
            cborText("fmt") to cborText("none"),
            cborText("attStmt") to cborMap(),
            cborText("authData") to cborBytes(authData),
        )

        val parsed = CborCoseParser.parseAttestationObject(attestationObject)
        assertContentEquals(rpIdHash, parsed.rpIdHash)
        assertEquals(0xC1.toByte(), parsed.flags)
        assertEquals(0x8000_0042L, parsed.signCount)
        assertContentEquals(aaguid, parsed.aaguid)
        assertContentEquals(credId, parsed.credentialId)
        assertEquals(Fido2Algorithm.ED25519, parsed.algorithm)
        assertContentEquals(ed25519Pub, parsed.publicKeyRaw)
    }

    @Test
    fun `parses ECDSA P-256 COSE key into 65-byte uncompressed SEC1 point`() {
        val x = ByteArray(32) { (0x10 + it).toByte() }
        val y = ByteArray(32) { (0x40 + it).toByte() }
        val coseKey = cborEc2P256Key(x, y)

        val (cborVal, endOffset) = CborCoseParser.decodeCborItem(coseKey)
        assertEquals(coseKey.size, endOffset)

        val parsed = CborCoseParser.parseCosePublicKey(cborVal)
        assertEquals(Fido2Algorithm.ECDSA_P256, parsed.algorithm)
        assertEquals(65, parsed.publicKeyRaw.size)
        assertEquals(0x04.toByte(), parsed.publicKeyRaw[0])
        assertContentEquals(x, parsed.publicKeyRaw.copyOfRange(1, 33))
        assertContentEquals(y, parsed.publicKeyRaw.copyOfRange(33, 65))
    }

    @Test
    fun `left-pads short ECDSA P-256 COSE coordinates to 32 bytes`() {
        val shortX = ByteArray(31) { 0x22 }
        val shortY = ByteArray(30) { 0x33 }
        val coseKey = cborEc2P256Key(shortX, shortY)

        val parsed = CborCoseParser.parseCosePublicKey(CborCoseParser.decodeCborExact(coseKey))
        assertEquals(65, parsed.publicKeyRaw.size)
        assertEquals(0x04.toByte(), parsed.publicKeyRaw[0])
        assertEquals(0x00.toByte(), parsed.publicKeyRaw[1])
        assertContentEquals(shortX, parsed.publicKeyRaw.copyOfRange(2, 33))
        assertEquals(0x00.toByte(), parsed.publicKeyRaw[33])
        assertEquals(0x00.toByte(), parsed.publicKeyRaw[34])
        assertContentEquals(shortY, parsed.publicKeyRaw.copyOfRange(35, 65))
    }

    @Test
    fun `parses assertion authData without attested credential data`() {
        val rpIdHash = ByteArray(32) { 0x55 }
        val authData = buildAuthData(
            rpIdHash = rpIdHash,
            flags = 0x05.toByte(),
            signCount = 42L,
        )

        val parsed = CborCoseParser.parseAuthenticatorData(authData)
        assertContentEquals(rpIdHash, parsed.rpIdHash)
        assertEquals(0x05.toByte(), parsed.flags)
        assertEquals(42L, parsed.signCount)
        assertNull(parsed.credentialId)
        assertNull(parsed.algorithm)
        assertNull(parsed.publicKeyRaw)
    }

    @Test
    fun `parses DER ECDSA signature with high-bit padding and short scalars`() {
        // r has high bit set -> DER prepends 0x00 (33 bytes)
        val expectedR = ByteArray(32) { 0x11 }.apply { this[0] = 0x8F.toByte() }
        // s has leading zero byte -> DER encodes 31 bytes
        val expectedS = ByteArray(32) { 0x22 }.apply { this[0] = 0x00; this[1] = 0x7E.toByte() }

        val der = encodeDerEcdsa(BigInteger(1, expectedR), BigInteger(1, expectedS))
        val raw64 = CborCoseParser.derEcdsaToRaw64(der)

        assertEquals(64, raw64.size)
        assertContentEquals(expectedR, raw64.copyOfRange(0, 32))
        assertContentEquals(expectedS, raw64.copyOfRange(32, 64))

        val assertion = Fido2Assertion(raw64, Fido2Flags.USER_PRESENCE, 7L)
        assertEquals(BigInteger(1, expectedR), assertion.ecdsaRBigInteger())
        assertEquals(BigInteger(1, expectedS), assertion.ecdsaSBigInteger())
    }

    @Test
    fun `rejects malformed DER ECDSA signatures`() {
        val validR = BigInteger(1, ByteArray(32) { 0x12 })
        val validS = BigInteger(1, ByteArray(32) { 0x34 })
        val validDer = encodeDerEcdsa(validR, validS)

        // Trailing garbage byte
        assertFailsWith<IllegalArgumentException> {
            CborCoseParser.parseDerEcdsaSignature(validDer + byteArrayOf(0x00))
        }
        // Wrong outer tag
        assertFailsWith<IllegalArgumentException> {
            CborCoseParser.parseDerEcdsaSignature(validDer.copyOf().apply { this[0] = 0x31 })
        }
        // Negative integer (sign bit set without leading 0x00)
        val negativeDer = byteArrayOf(
            0x30, 0x06,
            0x02, 0x01, 0x80.toByte(),
            0x02, 0x01, 0x01,
        )
        assertFailsWith<IllegalArgumentException> {
            CborCoseParser.parseDerEcdsaSignature(negativeDer)
        }
        // Zero scalar
        val zeroScalarDer = byteArrayOf(
            0x30, 0x06,
            0x02, 0x01, 0x00,
            0x02, 0x01, 0x01,
        )
        assertFailsWith<IllegalArgumentException> {
            CborCoseParser.parseDerEcdsaSignature(zeroScalarDer)
        }
        // Oversized scalar (33 unsigned bytes)
        val oversizedR = BigInteger(1, ByteArray(33) { 0x01 })
        assertFailsWith<IllegalArgumentException> {
            CborCoseParser.parseDerEcdsaSignature(encodeDerEcdsa(oversizedR, validS))
        }
    }

    @Test
    fun `parses indefinite length CBOR byte and text strings`() {
        val indefiniteBytes = byteArrayOf(
            0x5F,
            0x42, 0x0A, 0x0B,
            0x41, 0x0C,
            0xFF.toByte(),
        )
        val decodedBytes = CborCoseParser.decodeCborExact(indefiniteBytes) as CborCoseParser.CborValue.ByteString
        assertContentEquals(byteArrayOf(0x0A, 0x0B, 0x0C), decodedBytes.bytes)

        val indefiniteText = byteArrayOf(
            0x7F,
            0x62, 's'.code.toByte(), 's'.code.toByte(),
            0x62, 'h'.code.toByte(), ':'.code.toByte(),
            0xFF.toByte(),
        )
        val decodedText = CborCoseParser.decodeCborExact(indefiniteText) as CborCoseParser.CborValue.TextString
        assertEquals("ssh:", decodedText.text)
        assertTrue(decodedBytes.bytes.size == 3)
    }

    companion object {
        fun buildAuthData(
            rpIdHash: ByteArray,
            flags: Byte,
            signCount: Long,
            aaguid: ByteArray? = null,
            credId: ByteArray? = null,
            coseKey: ByteArray? = null,
            extensions: ByteArray? = null,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(rpIdHash)
            out.write(flags.toInt() and 0xFF)
            out.write(((signCount ushr 24) and 0xFF).toInt())
            out.write(((signCount ushr 16) and 0xFF).toInt())
            out.write(((signCount ushr 8) and 0xFF).toInt())
            out.write((signCount and 0xFF).toInt())
            if (aaguid != null && credId != null && coseKey != null) {
                out.write(aaguid)
                out.write((credId.size ushr 8) and 0xFF)
                out.write(credId.size and 0xFF)
                out.write(credId)
                out.write(coseKey)
            }
            if (extensions != null) {
                out.write(extensions)
            }
            return out.toByteArray()
        }

        fun cborEd25519Key(pubKey32: ByteArray): ByteArray = cborMap(
            cborInt(1) to cborInt(1), // kty = OKP
            cborInt(3) to cborInt(-8), // alg = EdDSA
            cborInt(-1) to cborInt(6), // crv = Ed25519
            cborInt(-2) to cborBytes(pubKey32),
        )

        fun cborEc2P256Key(x: ByteArray, y: ByteArray): ByteArray = cborMap(
            cborInt(1) to cborInt(2), // kty = EC2
            cborInt(3) to cborInt(-7), // alg = ES256
            cborInt(-1) to cborInt(1), // crv = P-256
            cborInt(-2) to cborBytes(x),
            cborInt(-3) to cborBytes(y),
        )

        fun cborInt(value: Long): ByteArray {
            return if (value >= 0) {
                cborHeader(0, value)
            } else {
                cborHeader(1, -1L - value)
            }
        }

        fun cborBytes(bytes: ByteArray): ByteArray {
            return cborHeader(2, bytes.size.toLong()) + bytes
        }

        fun cborText(text: String): ByteArray {
            val utf8 = text.toByteArray(Charsets.UTF_8)
            return cborHeader(3, utf8.size.toLong()) + utf8
        }

        fun cborArray(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(cborHeader(4, items.size.toLong()))
            items.forEach { out.write(it) }
            return out.toByteArray()
        }

        fun cborMap(vararg entries: Pair<ByteArray, ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(cborHeader(5, entries.size.toLong()))
            for ((k, v) in entries) {
                out.write(k)
                out.write(v)
            }
            return out.toByteArray()
        }

        private fun cborHeader(major: Int, value: Long): ByteArray {
            val prefix = major shl 5
            return when {
                value < 24 -> byteArrayOf((prefix or value.toInt()).toByte())
                value <= 0xFF -> byteArrayOf((prefix or 24).toByte(), value.toByte())
                value <= 0xFFFF -> byteArrayOf(
                    (prefix or 25).toByte(),
                    ((value ushr 8) and 0xFF).toByte(),
                    (value and 0xFF).toByte(),
                )

                else -> byteArrayOf(
                    (prefix or 26).toByte(),
                    ((value ushr 24) and 0xFF).toByte(),
                    ((value ushr 16) and 0xFF).toByte(),
                    ((value ushr 8) and 0xFF).toByte(),
                    (value and 0xFF).toByte(),
                )
            }
        }

        fun encodeDerEcdsa(r: BigInteger, s: BigInteger): ByteArray {
            fun encodeDerInt(v: BigInteger): ByteArray {
                val bytes = v.toByteArray()
                return byteArrayOf(0x02, bytes.size.toByte()) + bytes
            }

            val body = encodeDerInt(r) + encodeDerInt(s)
            return byteArrayOf(0x30, body.size.toByte()) + body
        }
    }
}
