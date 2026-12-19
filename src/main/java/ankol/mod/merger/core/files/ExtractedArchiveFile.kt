package ankol.mod.merger.core.files

import ankol.mod.merger.tools.text.TextCodex
import ankol.mod.merger.tools.text.TextEncoding
import java.nio.file.Files
import java.nio.file.Path

/**
 * 已解压到磁盘的压缩包文件条目，内容从 [filePath] 读取
 * @param fileHash 文件hash值
 * @param filePath 解压出来后的文件路径
 * @author Ankol
 */
class ExtractedArchiveFile(
    fileName: String,
    fileEntryName: String,
    archiveFileName: MutableList<String>,
    var fileHash: String? = null,
    var filePath: Path? = null
) : AbstractArchiveFile(fileName, fileEntryName, archiveFileName) {

    /**
     * 按文件开头的 BOM 解码（没有 BOM 时按 UTF-8），返回的内容不含 BOM
     */
    override fun getContent(): String {
        return TextCodex.decode(Files.readAllBytes(safeGetFilePath())).text
    }

    /**
     * 文件原来的编码，合并结果按这个编码写回
     */
    fun getEncoding(): TextEncoding {
        return TextCodex.detect(safeGetFilePath())
    }

    /**
     * 安全获取FullPathName，为空的情况下会抛出异常
     */
    fun safeGetFilePath(): Path {
        return filePath ?: throw IllegalArgumentException("Error, fullPathName is null")
    }
}
