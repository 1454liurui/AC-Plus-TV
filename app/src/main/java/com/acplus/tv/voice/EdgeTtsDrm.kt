package com.acplus.tv.voice

import java.security.SecureRandom

/**
 * Pure-Kotlin implementation of Microsoft Edge Read-Aloud v2 Sec-MS-GEC token (CS64 + SHA-256).
 * Zero external dependencies, enables natural zh-CN-XiaoxiaoNeural TTS on Android TV.
 */
@OptIn(ExperimentalUnsignedTypes::class)
internal object EdgeTtsDrm {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    const val CHROMIUM_MAJOR_VERSION = "143"
    const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"

    private const val WIN_EPOCH = 11644473600L
    private val rng = SecureRandom()

    private val SHA256_INITIAL = uintArrayOf(
        0x6A09E667u, 0xBB67AE85u, 0x3C6EF372u, 0xA54FF53Au,
        0x510E527Fu, 0x9B05688Cu, 0x1F83D9ABu, 0x5BE0CD19u,
    )
    private val SHA256_STATE = uintArrayOf(
        0xFD9FBEA2u, 0x91243CE7u, 0xBE499094u, 0xCD2E1E0Au,
        0x6C006F49u, 0x04BD35ABu, 0xFEB0A7E4u, 0x03EFFBD2u,
    )
    private val SHA256_SCHEDULE = uintArrayOf(
        0xEB24BF9Eu, 0x1558691Fu, 0xA0C09EE2u, 0x0CFA32BAu,
        0xA622EE8Cu, 0xD1DD9491u, 0xC0DD25A0u, 0xF9E70AB6u,
        0xF0C31573u, 0x7058CE4Eu, 0x7188E606u, 0x00E5AB33u,
        0xD258B060u, 0x72766564u,
    )
    private val SHA256_K = uintArrayOf(
        0x428A2F98u, 0x71374491u, 0xB5C0FBCFu, 0xE9B5DBA5u, 0x3956C25Bu, 0x59F111F1u, 0x923F82A4u, 0xAB1C5ED5u,
        0xD807AA98u, 0x12835B01u, 0x243185BEu, 0x550C7DC3u, 0x72BE5D74u, 0x80DEB1FEu, 0x9BDC06A7u, 0xC19BF174u,
        0xE49B69C1u, 0xEFBE4786u, 0x0FC19DC6u, 0x240CA1CCu, 0x2DE92C6Fu, 0x4A7484AAu, 0x5CB0A9DCu, 0x76F988DAu,
        0x983E5152u, 0xA831C66Du, 0xB00327C8u, 0xBF597FC7u, 0xC6E00BF3u, 0xD5A79147u, 0x06CA6351u, 0x14292967u,
        0x27B70A85u, 0x2E1B2138u, 0x4D2C6DFCu, 0x53380D13u, 0x650A7354u, 0x766A0ABBu, 0x81C2C92Eu, 0x92722C85u,
        0xA2BFE8A1u, 0xA81A664Bu, 0xC24B8B70u, 0xC76C51A3u, 0xD192E819u, 0xD6990624u, 0xF40E3585u, 0x106AA070u,
        0x19A4C116u, 0x1E376C08u, 0x2748774Cu, 0x34B0BCB5u, 0x391C0CB3u, 0x4ED8AA4Au, 0x5B9CCA4Fu, 0x682E6FF3u,
        0x748F82EEu, 0x78A5636Fu, 0x84C87814u, 0x8CC70208u, 0x90BEFFFAu, 0xA4506CEBu, 0xBEF9A3F7u, 0xC67178F2u,
    )
    private const val SHA256_ADJ = 0xC9DC06A7u
    private val SHA256_BLOCK_K = SHA256_K.copyOf().also { it[14] = SHA256_ADJ }
    private const val SHA256_S0_ADJ = 0x059C0B80u
    private const val SHA256_S1_ADJ = 0x000B92C0u

    private val CS64_COEFF = uintArrayOf(
        0xE82E91B1u, 0x44DE24C6u, 0x3BEB65BCu, 0xC89C5933u, 0x8D1EC211u, 0x314EF5D5u, 0xE92491B1u,
        0xF0A5B9D5u, 0x06064CF3u, 0xDA79FA60u, 0xBED20560u, 0x89F9C9F8u, 0x35FA38C6u, 0xCB49E3C6u,
    )
    private val CS64_OFF = uintArrayOf(
        0xB32700D0u, 0x88DFF51Du, 0x29514038u, 0xB328CBDFu, 0xD405B4D5u, 0x26E55F3Cu, 0x607801C6u,
        0x82B2C1FBu, 0xFA51A3DAu, 0x207CC464u, 0x3C3C74F3u, 0xD2D14B61u, 0xBB04A2C1u, 0xC5626167u,
    )
    private const val CS64_FACTOR = 0x82893933u
    private const val CS64_ADJ0 = 0xF2F90B1Au
    private const val CS64_ADJ1 = 0x0B1A0000u

    fun generateMuid(): String {
        val b = ByteArray(16).also { rng.nextBytes(it) }
        return b.joinToString("") { "%02X".format(it) }
    }

    fun generateSecMsGecV2(unixSec: Long = System.currentTimeMillis() / 1000L): String {
        var ticks = unixSec + WIN_EPOCH
        ticks -= ticks % 300L
        ticks *= 10_000_000L
        val data = "$ticks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = sha256Digest(data)
        val (w0, w1) = cs64Digest(data, digest)
        val cs64 = leHex32(w0) + leHex32(w1)
        val shaHex = digest.joinToString("") { "%02X".format(it) }
        return "$cs64-$shaHex"
    }

    private fun rotr(v: UInt, n: Int): UInt = (v shr n) or (v shl (32 - n))
    private fun rol16(v: UInt): UInt = (v shl 16) or (v shr 16)
    private fun sigma0(v: UInt): UInt = rotr(v, 7) xor rotr(v, 18) xor (v shr 3)
    private fun sigma1(v: UInt): UInt = rotr(v, 17) xor rotr(v, 19) xor (v shr 10)

    private fun sha256Rounds(state: UIntArray, w: UIntArray, firstRound: Int = 0): UIntArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val k = if (firstRound == 14) SHA256_BLOCK_K else SHA256_K
        for (i in firstRound until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = h + s1 + ch + k[i] + w[i]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = s0 + maj
            h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
        }
        return uintArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expandSchedule(w: UIntArray, from: Int = 16) {
        for (i in from until 64) {
            w[i] = sigma1(w[i - 2]) + w[i - 7] + sigma0(w[i - 15]) + w[i - 16]
        }
    }

    private fun beUInt(b: ByteArray, off: Int, len: Int): UInt {
        var v = 0u
        for (i in 0 until len) v = (v shl 8) or (b[off + i].toUInt() and 0xFFu)
        return v
    }

    private fun leUInt(b: ByteArray, off: Int): UInt =
        (b[off].toUInt() and 0xFFu) or
            ((b[off + 1].toUInt() and 0xFFu) shl 8) or
            ((b[off + 2].toUInt() and 0xFFu) shl 16) or
            ((b[off + 3].toUInt() and 0xFFu) shl 24)

    private fun leHex32(v: UInt): String =
        "%02X%02X%02X%02X".format(
            (v and 0xFFu).toInt(),
            ((v shr 8) and 0xFFu).toInt(),
            ((v shr 16) and 0xFFu).toInt(),
            ((v shr 24) and 0xFFu).toInt(),
        )

    private fun sha256Init(first7: ByteArray): UIntArray {
        val w = UIntArray(64)
        w[14] = beUInt(first7, 0, 3)
        w[15] = beUInt(first7, 3, 4)
        for (i in 16 until 30) {
            var v = SHA256_SCHEDULE[i - 16]
            if (i - 2 >= 14) {
                v += if (i == 16) sigma1(w[i - 2]) xor SHA256_S1_ADJ else sigma1(w[i - 2])
            }
            if (i - 7 >= 14) v += w[i - 7]
            if (i - 15 >= 14) {
                v += if (i == 29) sigma0(w[i - 15]) xor SHA256_S0_ADJ else sigma0(w[i - 15])
            }
            w[i] = v
        }
        w[30] = sigma1(w[28]) + w[23] + sigma0(w[15]) + w[14] + SHA256_ADJ - SHA256_K[14]
        expandSchedule(w, 31)
        val working = sha256Rounds(SHA256_STATE, w, 14)
        return UIntArray(8) { SHA256_INITIAL[it] + working[it] }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        val totalLen = 57 + data.size
        val tail = data.copyOfRange(7, data.size)
        val padZeros = ((55 - totalLen) % 64 + 64) % 64
        val padded = ByteArray(tail.size + 1 + padZeros + 8)
        System.arraycopy(tail, 0, padded, 0, tail.size)
        padded[tail.size] = 0x80.toByte()
        val bitLen = totalLen.toLong() * 8L
        for (i in 0 until 8) {
            padded[padded.size - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
        }
        var state = sha256Init(data.copyOfRange(0, 7))
        val w = UIntArray(64)
        var off = 0
        while (off < padded.size) {
            for (i in 0 until 16) w[i] = beUInt(padded, off + i * 4, 4)
            expandSchedule(w, 16)
            val working = sha256Rounds(state, w, 0)
            state = UIntArray(8) { state[it] + working[it] }
            off += 64
        }
        val out = ByteArray(32)
        for (i in 0 until 8) {
            val v = state[i]
            out[i * 4] = ((v shr 24) and 0xFFu).toByte()
            out[i * 4 + 1] = ((v shr 16) and 0xFFu).toByte()
            out[i * 4 + 2] = ((v shr 8) and 0xFFu).toByte()
            out[i * 4 + 3] = (v and 0xFFu).toByte()
        }
        return out
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<UInt, UInt> {
        val keyA = leUInt(digest, 0) or 1u
        val keyB = leUInt(digest, 4) or 1u
        val f0 = keyA * CS64_FACTOR
        val f1 = keyB * CS64_FACTOR

        val prefixed = ByteArray(1 + data.size).also { System.arraycopy(data, 0, it, 1, data.size) }
        val padLen = (prefixed.size + 3) and 3.inv()
        val rawWordCount = padLen / 4
        val wordCount = if (rawWordCount % 2 == 0) rawWordCount else rawWordCount + 1
        val buf = prefixed.copyOf(wordCount * 4)

        val terms = ArrayList<UInt>(14 + wordCount)
        val offsets = ArrayList<UInt>(14 + wordCount)
        for (i in 0 until 14) {
            terms.add(CS64_COEFF[i] * (if (i % 2 == 0) f0 else f1))
            offsets.add(CS64_OFF[i])
        }
        for (i in 0 until wordCount) {
            val w = leUInt(buf, i * 4)
            var term = w * (if (i % 2 == 0) keyA else keyB)
            var off = rol16(w) * (if (i % 2 == 0) 0xEF0569FBu else 0xC31713DBu)
            if (i == 0) {
                term += CS64_ADJ0 * f0
                off += CS64_ADJ1
            }
            terms.add(term)
            offsets.add(off)
        }

        var swapAcc = 0u
        var swapLast = 0u
        var state = 0u
        var acc = 0u
        var i = 0
        while (i < terms.size) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16(offsets[i] + x)
            var q = t * 0x76F50F34u
            swapAcc += rol16(q) * 0xC3EFEA97u + q
            t = rol16(offsets[i + 1] + y)
            q = t * 0x1881CE3Cu
            swapLast = rol16(q) * 0x35BD1EC9u + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111u
            state = rol16(state) * 0x87085B9Fu
            state = rol16(state) * 0x12CEB96Du
            state = rol16(state) * 0x257E1D83u
            acc += state
            t = state * keyB + y
            t = rol16(t) * 0xA27416F5u
            t = rol16(t) * 0xD38396FFu
            state = rol16(rol16(t) * 0x7C932B89u) * 0xBFA49F69u
            acc += state
            i += 2
        }
        return (swapLast xor state) to (swapAcc xor acc)
    }
}
