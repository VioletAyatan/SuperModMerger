package ankol.mod.merger.tools

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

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

    internal fun bomBytes(): ByteArray = bom.copyOf()

    internal fun matches(bytes: ByteArray): Boolean =
        bom.isNotEmpty() && bytes.size >= bom.size && bom.indices.all { bytes[it] == bom[it] }
}

/**
 * 按 BOM 读写文本，读出的字符串不含 BOM。
 */
object TextCodec {

    /** 按开头的 BOM 判断编码，没有 BOM 的当作 UTF-8 */
    fun detect(bytes: ByteArray): TextEncoding {
        // UTF-8 BOM 有 3 个字节，先判断它，再判断 2 个字节的 UTF-16 BOM
        return listOf(TextEncoding.UTF8_BOM, TextEncoding.UTF16LE, TextEncoding.UTF16BE)
            .firstOrNull { it.matches(bytes) } ?: TextEncoding.UTF8
    }

    fun detect(path: Path): TextEncoding {
        val head = Files.newInputStream(path).use { it.readNBytes(3) }
        return detect(head)
    }

    /**
     * 解码文本，去掉开头的 BOM。
     *
     * @param strict 为 true 时遇到不合法的字节直接抛异常（MOD 文件，和原来 Files.readString 的行为一致）；
     * 为 false 时用替换字符代替（原版文件，和原来 toString(UTF_8) 的行为一致）
     */
    fun decode(bytes: ByteArray, strict: Boolean = true): DecodedText {
        val encoding = detect(bytes)
        val action = if (strict) CodingErrorAction.REPORT else CodingErrorAction.REPLACE
        val decoder = encoding.charset.newDecoder()
            .onMalformedInput(action)
            .onUnmappableCharacter(action)
        val text = decoder.decode(ByteBuffer.wrap(bytes, encoding.bomSize, bytes.size - encoding.bomSize)).toString()
        return DecodedText(text, encoding)
    }

    /** 按指定编码编码文本，需要 BOM 的会写上 BOM */
    fun encode(text: String, encoding: TextEncoding): ByteArray {
        return encoding.bomBytes() + text.toByteArray(encoding.charset)
    }

    /** 按指定编码写文件，父目录不存在时会创建 */
    fun write(path: Path, text: String, encoding: TextEncoding) {
        path.parent?.let { Files.createDirectories(it) }
        Files.write(path, encode(text, encoding))
    }
}

/** 解码后的文本和它原来的编码 */
data class DecodedText(val text: String, val encoding: TextEncoding)
