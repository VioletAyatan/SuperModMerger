package ankol.mod.merger.tools

import ankol.mod.merger.core.files.ExtractedArchiveFile
import ankol.mod.merger.tools.Localizations.t
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile

/**
 * .pak file management utility
 *
 * @author Ankol
 */
object PakManager {
    private val NESTED_COUNTER = AtomicInteger(0)
    private val SANITIZE_REGEX = "[^a-zA-Z0-9._-]".toRegex()

    init {
        //Init plantform envrioment. Eg: windows=dll linux=sh
        SevenZip.initSevenZipFromPlatformJAR()
    }

    /**
     * Extract all files from a .pak file to a temporary directory (supports recursive extraction of nested archives)
     *
     * If the archive contains .pak, .zip, .7z, or .rar files, they will be recursively extracted.
     * This allows handling cases like "zip containing pak" and other nesting situations.
     *
     * 同一路径在多个嵌套包里出现时，后解压的覆盖先解压的。需要区分可选版本时用 [extractPakEntries]。
     *
     * @param pakPath Path to the pak file
     * @param tempDir Temporary extraction directory
     * @return File mapping (relative path -> FileSourceInfo), including source chain information
     */
    fun extractPak(archiveName: String, pakPath: Path, tempDir: Path): MutableMap<String, ExtractedArchiveFile> {
        val archiveFileMap = linkedMapOf<String, ExtractedArchiveFile>()
        for (entry in extractPakEntries(archiveName, pakPath, tempDir)) {
            archiveFileMap[entry.fileEntryName] = entry
        }
        return archiveFileMap
    }

    /**
     * 解压压缩包（含嵌套压缩包），返回全部文件条目，按解压顺序排列。
     *
     * 和 [extractPak] 不同，同一路径出现在多个嵌套包里时每个都会保留，
     * 条目的 [ExtractedArchiveFile.archiveFileNames] 记录了它来自哪一层压缩包。
     */
    fun extractPakEntries(archiveName: String, pakPath: Path, tempDir: Path): List<ExtractedArchiveFile> {
        tempDir.createDirectories()
        val entries = mutableListOf<ExtractedArchiveFile>()
        val archiveNames = mutableListOf(archiveName)
        extractRecursive(pakPath, tempDir, entries, archiveNames)
        return entries
    }

    /**
     * Recursively extract archives using sevenzipjbinding (supports ZIP, 7z, RAR and nested archives)
     *
     * When encountering .pak, .zip, .7z, or .rar files, they will be recursively extracted, and the source chain will be recorded.
     * @param pakPath Archive path
     * @param outputDir   Output directory
     * @param entries Extracted file entries, including source information
     * @param archiveNames Current archive names (for building source chain)
     */
    private fun extractRecursive(
        pakPath: Path,
        outputDir: Path,
        entries: MutableList<ExtractedArchiveFile>,
        archiveNames: MutableList<String>
    ) {
        val nestedArchives = mutableListOf<Pair<String, Path>>()

        RandomAccessFileInStream(RandomAccessFile(pakPath.toFile(), "r")).use { inStream ->
            SevenZip.openInArchive(null, inStream).use { inArchive ->
                val archiveCallback = ExtractArchiveCallback(inArchive, pakPath, archiveNames, entries, outputDir, nestedArchives)
                try {
                    inArchive.extract(null, false, archiveCallback)
                } catch (e: SevenZipException) {
                    archiveCallback.unsafeEntryError?.let { throw it }
                    throw e
                } finally {
                    archiveCallback.closeOutputStream()
                }
            }
        }

        nestedArchives.forEach { (nestedFileName, nestedPath) ->
            val sanitized = nestedFileName.replace(SANITIZE_REGEX, "_")
            val nestedDir = outputDir.resolve("_nested_${NESTED_COUNTER.getAndIncrement()}_$sanitized")
                .also { it.createDirectories() }
            val nestedArchiveNames = (archiveNames + nestedFileName).toMutableList()
            extractRecursive(nestedPath, nestedDir, entries, nestedArchiveNames)
        }
    }


    /**
     * Package merged files into a .pak file
     *
     * @param sourceDir Source directory (contains all files to be packaged)
     * @param pakPath   Output pak file path
     */
    fun createPak(sourceDir: Path, pakPath: Path) {
        Files.createDirectories(pakPath.parent)

        ZipArchiveOutputStream(pakPath.toFile()).use { zipOut ->
            Files.walk(sourceDir).use { pathStream ->
                pathStream
                    .filter { it.isRegularFile() }
                    .forEach { file: Path ->
                        try {
                            // Calculate relative path, use forward slash as path separator (ZIP standard)
                            val entryName = sourceDir.relativize(file)
                                .toString()
                                .replace(File.separator, "/")

                            ZipArchiveEntry(entryName).also { entry: ZipArchiveEntry ->
                                zipOut.putArchiveEntry(entry)
                                Files.copy(file, zipOut)
                                zipOut.closeArchiveEntry()
                            }
                        } catch (e: IOException) {
                            throw RuntimeException(t("PAK_MANAGER_FAILED_TO_ADD_FILE", file), e)
                        }
                    }
            }
        }
    }

    /**
     * Determine whether two files are identical in content
     *
     * @param file1 First file
     * @param file2 Second file
     * @return Whether the contents of the two files are identical
     * @throws IOException If the file is unreadable
     */
    fun areFilesIdentical(file1: ExtractedArchiveFile, file2: ExtractedArchiveFile): Boolean {
        return Files.size(file1.safeGetFilePath()) == Files.size(file2.safeGetFilePath())
                && file1.fileHash == file2.fileHash
    }
}
