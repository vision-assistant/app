package com.visionassistant.infrastructure.android.delivery.ota

import java.math.BigInteger
import java.security.MessageDigest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ed25519VerifierTest {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
    }

    @Test
    fun verifiesRfc8032Section71VectorsWithoutJavaApi33Signature() {
        // RFC 8032 Section 7.1 TEST 1 (empty message)
        val pk1 = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        val sig1 = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        assertTrue(Ed25519Verifier.verifyHex(pk1, ByteArray(0), sig1))

        // RFC 8032 Section 7.1 TEST 2 (message = 0x72)
        val pk2 = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        val sig2 = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
            "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
        assertTrue(Ed25519Verifier.verifyHex(pk2, byteArrayOf(0x72), sig2))

        // RFC 8032 Section 7.1 TEST 3 (message = 0xaf82)
        val pk3 = "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025"
        val sig3 = "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
            "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"
        assertTrue(Ed25519Verifier.verifyHex(pk3, byteArrayOf(0xaf.toByte(), 0x82.toByte()), sig3))

        // RFC 8032 Section 7.1 TEST SHA(abc)
        val pkSha = "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf"
        val sigSha = "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b589" +
            "09351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704"
        val shaAbc = MessageDigest.getInstance("SHA-512").digest("abc".toByteArray(Charsets.US_ASCII))
        assertTrue(Ed25519Verifier.verifyHex(pkSha, shaAbc, sigSha))
    }

    @Test
    fun rejectsTamperingMalleabilityAndInvalidCurvePoints() {
        val pk2 = hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        val msg2 = byteArrayOf(0x72)
        val sig2 = hex(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        )
        assertTrue(Ed25519Verifier.verify(pk2, msg2, sig2))

        // Bit flips in R and in S
        val badR = sig2.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        val badS = sig2.copyOf().apply { this[63] = (this[63].toInt() xor 0x01).toByte() }
        assertFalse(Ed25519Verifier.verify(pk2, msg2, badR))
        assertFalse(Ed25519Verifier.verify(pk2, msg2, badS))

        // Mutated message & swapped public key
        assertFalse(Ed25519Verifier.verify(pk2, byteArrayOf(0x73), sig2))
        val pk1 = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        assertFalse(Ed25519Verifier.verify(pk1, msg2, sig2))

        // RFC 8032 S >= L malleability attack must fail
        val l = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        val sBe = ByteArray(32) { i -> sig2[63 - i] }
        val sPlusL = BigInteger(1, sBe).add(l)
        val sPlusLBe = sPlusL.toByteArray()
        val malleableSig = sig2.copyOf()
        for (i in 0 until 32) malleableSig[32 + i] = 0
        for (i in 0 until minOf(32, sPlusLBe.size)) {
            malleableSig[32 + i] = sPlusLBe[sPlusLBe.size - 1 - i]
        }
        assertFalse(Ed25519Verifier.verify(pk2, msg2, malleableSig))

        // Reject identity / low-order public key (encoded y = 1 with sign = 0)
        val identityPk = ByteArray(32).apply { this[0] = 1 }
        assertFalse(Ed25519Verifier.verify(identityPk, ByteArray(0), sig2))

        // Reject non-canonical y >= p in R or A (0xFF...FF)
        val nonCanonical = ByteArray(32) { 0xFF.toByte() }.apply { this[31] = 0x7F }
        assertFalse(Ed25519Verifier.verify(nonCanonical, msg2, sig2))
        val badLengthSig = ByteArray(63)
        assertFalse(Ed25519Verifier.verify(pk2, msg2, badLengthSig))
    }
}
