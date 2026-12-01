package com.cubacupa.mytvbox

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/**
 * 115 的 app 接口加密（proapi.115.com/app/...）。
 *
 * 算法是 115 客户端里那套「RSA」：先用固定 4 字节 key 循环异或并整体反转，
 * 前面拼 16 个 0 字节再用 12 字节表异或，最后按 1024 位 RSA（PKCS#1 v1.5，填充全是 0x02）
 * 分块取模指数。响应反过来用同一个 n/e 做「解密」，剥掉首部到第一个 0 字节就是明文 JSON。
 *
 * 网页接口对分享文件只给「当前版本过低 / 文件大小超出限制」，app 接口才给真直链。
 */
object P115Crypto {

    private val G_KTS = intArrayOf(
        240, 229, 105, 174, 191, 220, 191, 138, 26, 69, 232, 190, 125, 166, 115, 184,
        222, 143, 231, 196, 69, 218, 134, 196, 155, 100, 139, 20, 106, 180, 241, 170,
        56, 1, 53, 158, 38, 105, 44, 134, 0, 107, 79, 165, 54, 52, 98, 166,
        42, 150, 104, 24, 242, 74, 253, 189, 107, 151, 143, 77, 143, 137, 19, 183,
        108, 142, 147, 237, 14, 13, 72, 62, 215, 47, 136, 216, 254, 254, 126, 134,
        80, 149, 79, 209, 235, 131, 38, 52, 219, 102, 123, 156, 126, 157, 122, 129,
        50, 234, 182, 51, 222, 58, 169, 89, 52, 102, 59, 170, 186, 129, 96, 72,
        185, 213, 129, 156, 248, 108, 132, 119, 255, 84, 120, 38, 95, 190, 232, 30,
        54, 159, 52, 128, 92, 69, 44, 155, 118, 213, 27, 143, 204, 195, 184, 245,
    )

    private val G_KEY_L = byteArrayOf(
        0x78, 0x06, 0xad.toByte(), 0x4c, 0x33, 0x86.toByte(),
        0x5d, 0x18, 0x4c, 0x01, 0x3f, 0x46,
    )

    private val RSA_KEY = byteArrayOf(0x8d.toByte(), 0xa5.toByte(), 0xa5.toByte(), 0x8d.toByte())

    private val N = BigInteger(
        "8686980c0f5a24c4b9d43020cd2c22703ff3f450756529058b1cf88f09b86021" +
            "36477198a6e2683149659bd122c33592fdb5ad47944ad1ea4d36c6b172aad633" +
            "8c3bb6ac6227502d010993ac967d1aef00f0c8e038de2e4d3bc2ec368af2e9f1" +
            "0a6f1eda4f7262f136420c07c331b871bf139f74f3010e3c4fe57df3afb71683", 16,
    )
    private val E = BigInteger.valueOf(65537)

    private const val BLOCK = 128          // 1024 位
    private const val CHUNK = BLOCK - 11   // PKCS#1 v1.5 每块最多 117 字节

    /**
     * 115 的异或不是整段循环：先按 len(src) % 4 吃掉开头几个字节（用 key 开头几个字节），
     * 剩下的从 key 开头重新分块。照抄这个错位规则，长度不是 4 的倍数时结果才对得上。
     */
    private fun xor115(src: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(src.size)
        val head = src.size and 0b11
        if (head != 0) {
            for (k in 0 until head) out[k] = (src[k].toInt() xor key[k].toInt()).toByte()
        }
        var pos = head
        while (pos < src.size) {
            val n = minOf(key.size, src.size - pos)
            for (k in 0 until n) out[pos + k] = (src[pos + k].toInt() xor key[k].toInt()).toByte()
            pos += n
        }
        return out
    }

    private fun genKey(randKey: ByteArray, skLen: Int): ByteArray {
        val k = ByteArray(skLen)
        var length = skLen * (skLen - 1)
        var index = 0
        for (i in 0 until skLen) {
            val x = ((randKey[i].toInt() and 0xFF) + G_KTS[index]) and 0xFF
            k[i] = (G_KTS[length] xor x).toByte()
            length -= skLen
            index += skLen
        }
        return k
    }

    private fun fixed(c: BigInteger): ByteArray {
        val raw = c.toByteArray()
        val skip = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val src = raw.copyOfRange(skip, raw.size)
        val out = ByteArray(BLOCK)
        if (src.size >= BLOCK) {
            System.arraycopy(src, src.size - BLOCK, out, 0, BLOCK)
        } else {
            System.arraycopy(src, 0, out, BLOCK - src.size, src.size)
        }
        return out
    }

    /** 明文 → base64 密文（就是 app 接口的 data 参数值） */
    fun encrypt(plain: String): String {
        val data = plain.toByteArray(Charsets.UTF_8)
        val tmp = xor115(data, RSA_KEY).reversedArray()
        val body = ByteArray(16) + xor115(tmp, G_KEY_L)
        val out = ByteArrayOutputStream()
        var off = 0
        while (off < body.size) {
            val len = minOf(CHUNK, body.size - off)
            val block = ByteArray(BLOCK)
            for (i in 1 until (BLOCK - 1 - len)) block[i] = 0x02
            block[BLOCK - 1 - len] = 0
            System.arraycopy(body, off, block, BLOCK - len, len)
            out.write(fixed(BigInteger(1, block).modPow(E, N)))
            off += len
        }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** base64 密文 → 明文 JSON 字符串 */
    fun decrypt(b64: String): String {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        val plain = ByteArrayOutputStream()
        var off = 0
        while (off + BLOCK <= raw.size) {
            val m = BigInteger(1, raw.copyOfRange(off, off + BLOCK)).modPow(E, N)
            var b = m.toByteArray()
            var start = 0
            if (b.size > 1 && b[0] == 0.toByte()) start = 1
            val idx = (start until b.size).firstOrNull { b[it] == 0.toByte() }
            if (idx != null) plain.write(b, idx + 1, b.size - idx - 1)
            off += BLOCK
        }
        val all = plain.toByteArray()
        if (all.size < 17) return ""
        val keyL = genKey(all.copyOfRange(0, 16), 12)
        val tmp = xor115(all.copyOfRange(16, all.size), keyL).reversedArray()
        return String(xor115(tmp, RSA_KEY), Charsets.UTF_8)
    }
}
