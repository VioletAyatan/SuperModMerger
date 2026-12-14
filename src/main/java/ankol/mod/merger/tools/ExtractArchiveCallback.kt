package ankol.mod.merger.tools

import ankol.mod.merger.core.files.ExtractedArchiveFile
import ankol.mod.merger.tools.Localizations.t
import ankol.mod.merger.tools.Tools.getEntryFileName
import net.sf.sevenzipjbinding.*
import java.io.OutputStream
import java.nio.file.Path
import java.util.zip.CRC32C
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.outputStream

class ExtractArchiveCallback(
    val inArchive: IInArchive,
    val pakPath: Path,
    val archiveNames: MutableList<String>,
    /**
     * 解压出的文件条目。同一路径可能出现多次（例如一个压缩包里带了几套可选 pak），由调用方决定用哪个
     */
    val archiveFileEntries: MutableList<ExtractedArchiveFile>,
    val outputDir: Path,
    val nestedArchives: MutableList<Pair<String, Path>>
) : IArchiveExtractCallback {
    private val log = logger()

    private lateinit var fileOutputPath: Path
    private var outputStream: OutputStream? = null
    private lateinit var fileEntryName: String
    private lateinit var fileName: String

    private var skipped = false
    private val crc32 = CRC32C()

    /**
     * 被 [ArchivePathGuard] 拒绝的不安全条目
     */
    var unsafeEntryError: SecurityException? = null
        private set

    override fun getStream(
        index: Int,
        extractAskMode: ExtractAskMode
    ): ISequentialOutStream? {
        skipped = false
        val rawEntryName = inArchive.getProperty(index, PropID.PATH) as String
        val isFolder = inArchive.getProperty(index, PropID.IS_FOLDER) as Boolean

        if (isFolder) {
            skipped = true
            return null
        }

        val pakName = pakPath.fileName.nameWithoutExtension
        val resolvedEntry = try {
            ArchivePathGuard.resolve(outputDir, normalize(rawEntryName, pakName))
        } catch (e: SecurityException) {
            unsafeEntryError = e
            throw e
        }
        fileEntryName = resolvedEntry.relativeEntryName
        fileName = getEntryFileName(fileEntryName)

        fileOutputPath = resolvedEntry.outputPath
        fileOutputPath.parent.createDirectories()
        // 上一个条目如果没走到 setOperationResult（异常中断），先把它的流关掉
        closeOutputStream()
        val stream = fileOutputPath.outputStream()
        outputStream = stream

        return ISequentialOutStream { data ->
            stream.write(data)
            crc32.update(data)
            data.size
        }
    }

    override fun setOperationResult(result: ExtractOperationResult) {
        if (skipped) return

        val fileHash = crc32.value.toString()
        closeOutputStream()
        crc32.reset()

        if (result != ExtractOperationResult.OK) {
            fileOutputPath.deleteIfExists()
            log.warn("Failed to extract entry '{}' from '{}': {}", fileEntryName, pakPath, result)
            ErrorReporter.addErrorReport(
                archiveNames.joinToString(" -> "),
                fileEntryName,
                t("ERROR_EXTRACT_ENTRY_FAILED", result)
            )
            return
        }

        if (isArchiveFile(fileName)) {
            nestedArchives.add(fileName to fileOutputPath)
        } else {
            archiveFileEntries.add(
                ExtractedArchiveFile(
                    fileName,
                    fileEntryName,
                    archiveNames,
                    fileHash,
                    fileOutputPath
                )
            )
        }
    }

    override fun prepareOperation(extractAskMode: ExtractAskMode) = Unit

    override fun setTotal(total: Long) = Unit

    override fun setCompleted(complete: Long) = Unit

    /**
     * 关闭当前条目的输出流。解压中途抛异常时 setOperationResult 不会被调用，调用方要在 finally 里调这个
     */
    fun closeOutputStream() {
        val stream = outputStream ?: return
        outputStream = null
        try {
            stream.close()
        } catch (e: Exception) {
            log.warn("Failed to close output stream for '{}': {}", fileOutputPath, e.message)
        }
    }

    /**
     * 规范化条目路径：去掉开头与压缩包同名的那一层目录（两种分隔符都识别）。
     * 部分 RAR 包解压出的条目会带上压缩包名作为前缀，不去掉会导致路径与基准包对不上。
     * @param entryName 压缩包条目名称
     * @param pakName pak名称
     */
    private fun normalize(entryName: String, pakName: String): String {
        if (entryName.length > pakName.length + 1
            && entryName.startsWith(pakName)
            && (entryName[pakName.length] == '/' || entryName[pakName.length] == '\\')
        ) {
            return entryName.substring(pakName.length + 1)
        }
        return entryName
    }

    /**
     * Determine whether the file is a supported archive format
     *
     * @param fileName File name
     * @return Whether it is an archive file
     */
    private fun isArchiveFile(fileName: String): Boolean =
        fileName.endsWith(".pak", ignoreCase = true) ||
                fileName.endsWith(".zip", ignoreCase = true) ||
                fileName.endsWith(".7z", ignoreCase = true) ||
                fileName.endsWith(".rar", ignoreCase = true)
}
