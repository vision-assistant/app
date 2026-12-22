package com.visionassistant.infrastructure.android.delivery.ota

import java.math.BigInteger
import java.security.MessageDigest

/** Public fixture key from RFC 8032. This file is confined to the host test variant. */
internal object OtaTestChannel {
    private val testSeedHex = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
    val testPubHex = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"

    // Minimal test-only Ed25519 signer (only used to forge valid/tampered test fixtures against Ed25519Verifier).
    private object TestEd25519Signer {
        private val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val l = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        private val d = BigInteger.valueOf(-121665L).multiply(BigInteger.valueOf(121666L).modInverse(p)).mod(p)
        private val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(p)).mod(p)
        private val bx = run {
            val y2 = by.multiply(by).mod(p)
            val u = y2.subtract(BigInteger.ONE).mod(p)
            val v = d.multiply(y2).add(BigInteger.ONE).mod(p)
            val v3 = v.modPow(BigInteger.valueOf(3), p)
            val v7 = v3.multiply(v3).mod(p).multiply(v).mod(p)
            var x = u.multiply(v3).mod(p).multiply(u.multiply(v7).mod(p).modPow(p.subtract(BigInteger.valueOf(5)).shiftRight(3), p)).mod(p)
            if (v.multiply(x).mod(p).multiply(x).mod(p) != u) {
                x = x.multiply(BigInteger.valueOf(2).modPow(p.subtract(BigInteger.ONE).shiftRight(2), p)).mod(p)
            }
            if (x.testBit(0)) p.subtract(x) else x
        }

        private data class Pt(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)
        private val id = Pt(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
        private val base = Pt(bx, by, BigInteger.ONE, bx.multiply(by).mod(p))

        private fun add(a: Pt, b: Pt): Pt {
            val aa = a.y.subtract(a.x).multiply(b.y.subtract(b.x)).mod(p)
            val bb = a.y.add(a.x).multiply(b.y.add(b.x)).mod(p)
            val cc = BigInteger.valueOf(2).multiply(d).mod(p).multiply(a.t).mod(p).multiply(b.t).mod(p)
            val dd = BigInteger.valueOf(2).multiply(a.z).mod(p).multiply(b.z).mod(p)
            val e = bb.subtract(aa).mod(p)
            val f = dd.subtract(cc).mod(p)
            val g = dd.add(cc).mod(p)
            val h = bb.add(aa).mod(p)
            return Pt(e.multiply(f).mod(p), g.multiply(h).mod(p), f.multiply(g).mod(p), e.multiply(h).mod(p))
        }

        private fun mul(s: BigInteger): Pt {
            var r = id
            var addend = base
            for (i in 0 until s.bitLength()) {
                if (s.testBit(i)) r = add(r, addend)
                addend = add(addend, addend)
            }
            return r
        }

        private fun encode(pt: Pt): ByteArray {
            val invZ = pt.z.modInverse(p)
            val x = pt.x.multiply(invZ).mod(p)
            val y = pt.y.multiply(invZ).mod(p)
            val yBe = y.toByteArray()
            val out = ByteArray(32)
            for (i in 0 until minOf(32, yBe.size)) out[i] = yBe[yBe.size - 1 - i]
            if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        private fun leInt(b: ByteArray): BigInteger {
            val be = ByteArray(b.size) { i -> b[b.size - 1 - i] }
            return BigInteger(1, be)
        }

        fun signHex(seedHex: String, msg: ByteArray): String {
            val seed = ByteArray(32) { i ->
                ((Character.digit(seedHex[i * 2], 16) shl 4) or Character.digit(seedHex[i * 2 + 1], 16)).toByte()
            }
            val h = MessageDigest.getInstance("SHA-512").digest(seed)
            val aBytes = h.copyOfRange(0, 32)
            aBytes[0] = (aBytes[0].toInt() and 248).toByte()
            aBytes[31] = ((aBytes[31].toInt() and 127) or 64).toByte()
            val a = leInt(aBytes)
            val pk = encode(mul(a))
            val r = leInt(MessageDigest.getInstance("SHA-512").apply { update(h, 32, 32); update(msg) }.digest()).mod(l)
            val rEnc = encode(mul(r))
            val k = leInt(MessageDigest.getInstance("SHA-512").apply { update(rEnc); update(pk); update(msg) }.digest()).mod(l)
            val s = r.add(k.multiply(a)).mod(l)
            val sBe = s.toByteArray()
            val sOut = ByteArray(32)
            for (i in 0 until minOf(32, sBe.size)) sOut[i] = sBe[sBe.size - 1 - i]
            return (rEnc + sOut).joinToString("") { "%02x".format(it) }
        }
    }

    fun sha256(bytes: ByteArray): String = SignedOtaValidator.sha256Hex(bytes)

    fun sign(payload: ByteArray) = TestEd25519Signer.signHex(testSeedHex, payload)

    fun signedManifestJson(
        seq: Long = 2L,
        version: String = "1.0.1",
        revision: String = "1234567890abcdef1234567890abcdef12345678",
        catalogPath: String = "manifests/catalog-v1.0.1.json",
        catalogBytes: ByteArray,
        minAppVc: Long = 1L,
        maxAppVc: Long = 0L,
        qnnAbi: String = ReleasePin.QNN_SDK_ABI,
        repo: String = ReleasePin.REPOSITORY,
        tamperSig: Boolean = false,
    ): String {
        val dto = SignedChannelManifestDto(
            schemaVersion = 1,
            channel = "stable",
            status = "active",
            repository = repo,
            catalogSeq = seq,
            activeVersion = version,
            revision = revision,
            activeCatalog = catalogPath,
            catalogSha256 = sha256(catalogBytes),
            minAppVersionCode = minAppVc,
            maxAppVersionCode = maxAppVc,
            qnnSdkAbi = qnnAbi,
        )
        val payload = requireNotNull(SignedOtaValidator.canonicalPayload(dto))
        var sig = sign(payload)
        if (tamperSig) {
            sig = (if (sig[0] == 'a') 'b' else 'a') + sig.substring(1)
        }
        return """
            {
              "schemaVersion": 1,
              "channel": "stable",
              "status": "active",
              "repository": "$repo",
              "catalogSeq": $seq,
              "activeVersion": "$version",
              "revision": "$revision",
              "activeCatalog": "$catalogPath",
              "catalogSha256": "${sha256(catalogBytes)}",
              "minAppVersionCode": $minAppVc,
              "maxAppVersionCode": $maxAppVc,
              "qnnSdkAbi": "$qnnAbi",
              "signatureEd25519": "$sig"
            }
        """.trimIndent()
    }
}
