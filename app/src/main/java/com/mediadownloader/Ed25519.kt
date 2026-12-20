package com.mediadownloader

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Self-contained RFC 8032 Ed25519 signature verification.
 *
 * Implemented locally so license verification works on every supported API level
 * without relying on Conscrypt/JCA provider availability or bundling BouncyCastle.
 */
internal object Ed25519 {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P))
        .mod(P)
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2)
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val BASE_POINT: Point = decodePoint(hexToBytes("5866666666666666666666666666666666666666666666666666666666666666"))
        ?: error("Invalid Ed25519 base point")
    private val EIGHT: BigInteger = BigInteger.valueOf(8)

    private data class Point(val x: BigInteger, val y: BigInteger)

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        return try {
            val rBytes = signature.copyOfRange(0, 32)
            val sBytes = signature.copyOfRange(32, 64)
            val s = littleEndianToInteger(sBytes)
            if (s >= L) return false

            val publicPoint = decodePoint(publicKey) ?: return false
            val rPoint = decodePoint(rBytes) ?: return false

            val digest = MessageDigest.getInstance("SHA-512")
            digest.update(rBytes)
            digest.update(publicKey)
            digest.update(message)
            val h = littleEndianToInteger(digest.digest()).mod(L)

            val left = scalarMultiply(s, BASE_POINT)
            val right = addPoints(rPoint, scalarMultiply(h, publicPoint))
            left == right || multiplyByCofactor(left) == multiplyByCofactor(right)
        } catch (_: Exception) {
            false
        }
    }

    private fun multiplyByCofactor(point: Point): Point = scalarMultiply(EIGHT, point)

    private fun addPoints(a: Point, b: Point): Point {
        val x1y2 = a.x.multiply(b.y).mod(P)
        val y1x2 = a.y.multiply(b.x).mod(P)
        val y1y2 = a.y.multiply(b.y).mod(P)
        val x1x2 = a.x.multiply(b.x).mod(P)
        val dxy = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P)
        val x3 = x1y2.add(y1x2).mod(P).multiply(inverse(BigInteger.ONE.add(dxy).mod(P))).mod(P)
        val y3 = y1y2.add(x1x2).mod(P).multiply(inverse(BigInteger.ONE.subtract(dxy).mod(P))).mod(P)
        return Point(x3, y3)
    }

    private fun scalarMultiply(scalar: BigInteger, point: Point): Point {
        var result = Point(BigInteger.ZERO, BigInteger.ONE)
        var addend = point
        val bits = scalar.bitLength()
        for (i in 0 until bits) {
            if (scalar.testBit(i)) result = addPoints(result, addend)
            addend = addPoints(addend, addend)
        }
        return result
    }

    private fun decodePoint(encoded: ByteArray): Point? {
        if (encoded.size != 32) return null
        val copy = encoded.copyOf()
        val sign = (copy[31].toInt() ushr 7) and 1
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = littleEndianToInteger(copy)
        if (y >= P) return null
        val x = recoverX(y, sign) ?: return null
        return Point(x, y)
    }

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val v3 = v.multiply(v).mod(P).multiply(v).mod(P)
        val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
        val exponent = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
        var x = u.multiply(v3).mod(P)
            .multiply(u.multiply(v7).mod(P).modPow(exponent, P))
            .mod(P)
        val vx2 = v.multiply(x.multiply(x).mod(P)).mod(P)
        if (vx2 != u) {
            if (vx2 == P.subtract(u).mod(P)) {
                x = x.multiply(SQRT_M1).mod(P)
            } else {
                return null
            }
        }
        if (x.testBit(0) != (sign == 1)) {
            x = P.subtract(x).mod(P)
        }
        if (x.signum() == 0 && sign == 1) return null
        if (x.multiply(x).negate().add(y2).mod(P) !=
            BigInteger.ONE.add(D.multiply(x.multiply(x).mod(P)).multiply(y2).mod(P)).mod(P)
        ) {
            return null
        }
        return x
    }

    private fun inverse(value: BigInteger): BigInteger = value.modInverse(P)

    private fun littleEndianToInteger(bytes: ByteArray): BigInteger {
        val reversed = ByteArray(bytes.size)
        for (i in bytes.indices) reversed[i] = bytes[bytes.size - 1 - i]
        return BigInteger(1, reversed)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
