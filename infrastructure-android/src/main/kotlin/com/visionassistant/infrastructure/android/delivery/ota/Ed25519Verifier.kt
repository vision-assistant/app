package com.visionassistant.infrastructure.android.delivery.ota

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Pure Kotlin RFC 8032 Ed25519 verifier safe on minSdk 28 (Android 9+).
 * Standard JCA `Signature.getInstance("Ed25519")` requires API 33+ and crashes on Android 9-12.
 */
internal object Ed25519Verifier {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger =
        BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val THREE: BigInteger = BigInteger.valueOf(3)
    private val EIGHT: BigInteger = BigInteger.valueOf(8)
    private val P_MINUS_5_OVER_8: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
    private val D: BigInteger = BigInteger.valueOf(-121665L)
        .multiply(BigInteger.valueOf(121666L).modInverse(P))
        .mod(P)
    private val SQRT_M1: BigInteger = TWO
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val BY: BigInteger = BigInteger.valueOf(4)
        .multiply(BigInteger.valueOf(5).modInverse(P))
        .mod(P)
    private val BX: BigInteger = requireNotNull(recoverX(BY, 0))

    private data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    )

    private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    private val BASE = ExtPoint(BX, BY, BigInteger.ONE, BX.multiply(BY).mod(P))

    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
    private val HEX_128 = Regex("^[0-9a-fA-F]{128}$")

    fun verifyHex(publicKeyHex: String, message: ByteArray, signatureHex: String): Boolean {
        if (!HEX_64.matches(publicKeyHex) || !HEX_128.matches(signatureHex)) return false
        return verify(decodeHex(publicKeyHex), message, decodeHex(signatureHex))
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false

        val aPoint = decodePoint(publicKey, 0) ?: return false
        val rPoint = decodePoint(signature, 0) ?: return false

        // Reject identity and small-order torsion keys.
        if (pointsEqual(scalarMult(aPoint, EIGHT), IDENTITY)) return false

        // RFC 8032 Section 5.1.7 strict scalar bound: 0 <= S < L (anti-malleability).
        val s = fromLittleEndian(signature, 32, 32)
        if (s >= L) return false

        val digest = MessageDigest.getInstance("SHA-512").apply {
            update(signature, 0, 32)
            update(publicKey, 0, 32)
            update(message)
        }.digest()
        val k = fromLittleEndian(digest, 0, 64).mod(L)

        val lhs = scalarMult(BASE, s)
        val rhs = pointAdd(rPoint, scalarMult(aPoint, k))
        return pointsEqual(lhs, rhs)
    }

    private fun decodePoint(src: ByteArray, offset: Int): ExtPoint? {
        val last = src[offset + 31].toInt() and 0xFF
        val sign = (last ushr 7) and 1
        val copy = src.copyOfRange(offset, offset + 32)
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(copy, 0, 32)
        val x = recoverX(y, sign) ?: return null
        return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        if (v.signum() == 0) return null

        val v3 = v.modPow(THREE, P)
        val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
        val uv7 = u.multiply(v7).mod(P)
        var x = u.multiply(v3).mod(P).multiply(uv7.modPow(P_MINUS_5_OVER_8, P)).mod(P)

        val check = v.multiply(x).mod(P).multiply(x).mod(P)
        if (check != u) {
            if (check == P.subtract(u).mod(P)) {
                x = x.multiply(SQRT_M1).mod(P)
            } else {
                return null
            }
        }
        if (x.signum() == 0 && sign == 1) return null
        val xBit = if (x.testBit(0)) 1 else 0
        if (xBit != sign) {
            x = P.subtract(x)
        }
        return x
    }

    private fun pointAdd(p: ExtPoint, q: ExtPoint): ExtPoint {
        val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(P)
        val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(P)
        val c = TWO.multiply(D).mod(P).multiply(p.t).mod(P).multiply(q.t).mod(P)
        val d = TWO.multiply(p.z).mod(P).multiply(q.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return ExtPoint(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P),
        )
    }

    private fun scalarMult(point: ExtPoint, scalar: BigInteger): ExtPoint {
        var acc = IDENTITY
        var addend = point
        val bits = scalar.bitLength()
        for (i in 0 until bits) {
            if (scalar.testBit(i)) {
                acc = pointAdd(acc, addend)
            }
            addend = pointAdd(addend, addend)
        }
        return acc
    }

    private fun pointsEqual(p: ExtPoint, q: ExtPoint): Boolean {
        val xMatch = p.x.multiply(q.z).subtract(q.x.multiply(p.z)).mod(P).signum() == 0
        val yMatch = p.y.multiply(q.z).subtract(q.y.multiply(p.z)).mod(P).signum() == 0
        return xMatch && yMatch
    }

    private fun fromLittleEndian(src: ByteArray, offset: Int, len: Int): BigInteger {
        val be = ByteArray(len)
        for (i in 0 until len) {
            be[len - 1 - i] = src[offset + i]
        }
        return BigInteger(1, be)
    }

    private fun decodeHex(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        val hi = Character.digit(hex[i * 2], 16)
        val lo = Character.digit(hex[i * 2 + 1], 16)
        ((hi shl 4) or lo).toByte()
    }
}
