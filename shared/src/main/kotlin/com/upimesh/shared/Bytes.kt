package com.upimesh.shared

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64

/** Thrown when bytes received from the network are not a valid message. */
class FormatException(message: String) : IllegalArgumentException(message)

object Bytes {
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hex(data: ByteArray): String {
        val sb = StringBuilder(data.size * 2)
        for (b in data) {
            val v = b.toInt() and 0xff
            sb.append("0123456789abcdef"[v shr 4])
            sb.append("0123456789abcdef"[v and 0x0f])
        }
        return sb.toString()
    }

    fun fromHex(s: String): ByteArray {
        if (s.length % 2 != 0) throw FormatException("odd hex length")
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[2 * i], 16)
            val lo = Character.digit(s[2 * i + 1], 16)
            if (hi < 0 || lo < 0) throw FormatException("bad hex")
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** URL-safe base64 without padding: used for every binary value in the JSON APIs. */
    fun b64(data: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    /** Accepts both URL-safe and standard base64, with or without padding. */
    fun unb64(s: String): ByteArray {
        val cleaned = s.trim().replace('+', '-').replace('/', '_').trimEnd('=')
        try {
            return Base64.getUrlDecoder().decode(cleaned)
        } catch (e: IllegalArgumentException) {
            throw FormatException("invalid base64")
        }
    }

    /** Compares two byte arrays in constant time (so timing does not leak where they differ). */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)
}

/**
 * Writes values in a fixed, unambiguous binary layout. Signatures are computed over
 * these bytes, so the same object must always produce exactly the same bytes.
 */
class ByteWriter {
    private val buffer = ByteArrayOutputStream()
    private val out = DataOutputStream(buffer)

    fun byte(v: Int): ByteWriter { out.writeByte(v); return this }
    fun int(v: Int): ByteWriter { out.writeInt(v); return this }
    fun long(v: Long): ByteWriter { out.writeLong(v); return this }
    fun raw(b: ByteArray): ByteWriter { out.write(b); return this }
    fun bytes(b: ByteArray): ByteWriter { out.writeInt(b.size); out.write(b); return this }
    fun string(s: String): ByteWriter = bytes(s.toByteArray(Charsets.UTF_8))
    fun toByteArray(): ByteArray { out.flush(); return buffer.toByteArray() }
}

/** Reads what [ByteWriter] wrote, rejecting anything malformed or oversized. */
class ByteReader(private val data: ByteArray) {
    private val input = DataInputStream(ByteArrayInputStream(data))

    private fun remaining(): Int = input.available()

    private fun need(n: Int) {
        if (n < 0 || remaining() < n) throw FormatException("message truncated")
    }

    fun byte(): Int { need(1); return input.readUnsignedByte() }
    fun int(): Int { need(4); return input.readInt() }
    fun long(): Long { need(8); return input.readLong() }

    fun raw(n: Int): ByteArray { need(n); val b = ByteArray(n); input.readFully(b); return b }

    fun bytes(maxLen: Int = 16 * 1024): ByteArray {
        val len = int()
        if (len < 0 || len > maxLen) throw FormatException("field too large")
        return raw(len)
    }

    fun string(maxLen: Int = 256): String = String(bytes(maxLen), Charsets.UTF_8)

    fun expectMagic(magic: String) {
        val got = String(raw(magic.length), Charsets.US_ASCII)
        if (got != magic) throw FormatException("wrong message type (expected $magic)")
    }

    fun requireEnd() {
        if (remaining() != 0) throw FormatException("unexpected trailing bytes")
    }
}
