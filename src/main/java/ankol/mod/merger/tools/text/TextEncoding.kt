package ankol.mod.merger.tools.text

import java.nio.charset.Charset

/**
 * 文本文件的编码，按文件开头的 BOM 判断。
 *
 * 游戏里大部分脚本是不带 BOM 的 UTF-8，少数（如 panel/icons_*.scr）是带 BOM 的 UTF-16LE，
 * 合并后要按原来的编码写回去，否则游戏读到的就是另一种编码的文件。
 */
enum class TextEncoding(val charset: Charset, private val bom: ByteArray) {
    UTF8(Charsets.UTF_8, byteArrayOf()),
    UTF8_BOM(Charsets.UTF_8, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())),
    UTF16LE(Charsets.UTF_16LE, byteArrayOf(0xFF.toByte(), 0xFE.toByte())),
    UTF16BE(Charsets.UTF_16BE, byteArrayOf(0xFE.toByte(), 0xFF.toByte()));

    val bomSize: Int get() = bom.size

    internal fun bomBytes(): ByteArray {
        return bom.copyOf()
    }

    internal fun matches(bytes: ByteArray): Boolean {
        return bom.isNotEmpty() && bytes.size >= bom.size && bom.indices.all { bytes[it] == bom[it] }
    }

}