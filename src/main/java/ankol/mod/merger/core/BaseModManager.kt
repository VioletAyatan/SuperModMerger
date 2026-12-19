package ankol.mod.merger.core

import ankol.mod.merger.core.files.BaseFile
import ankol.mod.merger.domain.ParsedResult
import ankol.mod.merger.exception.ExitProcessException
import ankol.mod.merger.tools.ConsoleColorPrinter
import ankol.mod.merger.tools.Localizations.t
import ankol.mod.merger.tools.SoftLruCache
import ankol.mod.merger.tools.Tools.getEntryFileName
import ankol.mod.merger.tools.logger
import ankol.mod.merger.tools.text.TextCodex
import ankol.mod.merger.tools.text.TextEncoding
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.simple.ISimpleInArchiveItem
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.AutoCloseable
import java.nio.file.Path
import kotlin.io.path.exists

/**
 * Base MOD Manager
 * Responsible for operations related to the base MOD
 *
 * @author Ankol
 */
class BaseModManager(private val basePakDirPath: Path) : AutoCloseable {
    private val log = logger()

    /**
     * Mapping from file name to standard path
     * Key: file name (lowercase)
     * Value: relative path in the base MOD
     */
    var indexedBaseModFileMap: MutableMap<String, BaseFile> = mutableMapOf()

    /**
     * Whether the base MOD has been loaded
     */
    var isLoaded = false

    private val basePakSet = setOf("data0.pak", "data1.pak", "databt.mpak")

    /** AST tree cache **/
    private val astTreeCache = SoftLruCache<String, ParsedResult<*>>(2048)

    /** File content cache **/
    private val fileContentCache = SoftLruCache<String, CachedBaseFile>(2048)

    private data class CachedBaseFile(
        val content: String, //文件内容
        val encoding: TextEncoding = TextEncoding.UTF8, //文件编码
    )

    /**
     * Reuse zip-connection to avoid repeatedly opening and closing the same file, which is costly.
     * Keep it open until the merge is complete, then close it in the close() method.
     */
    private lateinit var zipFileConnections: Map<String, IInArchive>

    /**
     * 每个压缩包连接底下打开的文件流。IInArchive.close() 不会关它，要单独关
     */
    private val archiveStreams = mutableListOf<RandomAccessFileInStream>()

    init {
        load()
    }

    /**
     * Load the base MOD
     */
    fun load() {
        if (isLoaded) {
            ConsoleColorPrinter.warning(t("BASE_MOD_ALREADY_LOADED"))
            return
        }
        val startTime = System.currentTimeMillis()
        this.zipFileConnections = openArchiveConnection()
        try {
            this.indexedBaseModFileMap = indexBasePack(zipFileConnections)
        } catch (e: Throwable) {
            // 在构造函数里失败时调用方拿不到对象，没法 close，这里自己收拾
            close()
            throw e
        }
        this.isLoaded = true
        val timetake = System.currentTimeMillis() - startTime
        ConsoleColorPrinter.success(
            t(
                "BASE_MOD_INDEXED_FILES",
                basePakDirPath.fileName,
                indexedBaseModFileMap.size,
                timetake
            )
        )
    }

    /**
     * Validate the base MOD path and establish Zip connections
     */
    private fun openArchiveConnection(): MutableMap<String, IInArchive> {
        if (!basePakDirPath.exists()) {
            throw IOException(t("BASE_MOD_FILE_NOT_FOUND", basePakDirPath))
        }
        val connectionMap = mutableMapOf<String, IInArchive>()
        try {
            for (pakName in basePakSet) {
                try {
                    val resolvePath = basePakDirPath.resolve(pakName)
                    if (resolvePath.exists()) {
                        //Establish archive connection
                        val inStream = RandomAccessFileInStream(RandomAccessFile(resolvePath.toFile(), "r"))
                        val inArchive = try {
                            SevenZip.openInArchive(null, inStream)
                        } catch (e: Throwable) {
                            // 打不开时流已经开了，先关掉再往外抛
                            closeQuietly(pakName) { inStream.close() }
                            throw e
                        }
                        archiveStreams.add(inStream)
                        connectionMap[pakName] = inArchive
                    }
                } catch (e: RuntimeException) {
                    log.error("Failed to create zip file $pakName. Reason: ${e.message}", e)
                }
            }
        } catch (e: Throwable) {
            // 已经打开的包要关掉，否则文件一直被占用
            connectionMap.forEach { (pakName, inArchive) -> closeQuietly(pakName) { inArchive.close() } }
            archiveStreams.forEach { inStream -> closeQuietly("file stream") { inStream.close() } }
            archiveStreams.clear()
            throw e
        }
        if (connectionMap.isEmpty()) {
            throw ExitProcessException(1, t("BASE_MOD_NO_VALID_PAK_FOUND", basePakDirPath))
        }
        return connectionMap
    }

    /**
     * Index the base game PAK, create a mapping table for the files inside for subsequent operations
     */
    private fun indexBasePack(archiveConnection: Map<String, IInArchive>): MutableMap<String, BaseFile> {
        val pakIndexMap = HashMap<String, BaseFile>()
        archiveConnection.forEach { [pakName, inArchive] ->
            inArchive.simpleInterface.archiveItems.forEach { archiveEntry: ISimpleInArchiveItem ->
                if (!archiveEntry.isFolder) {
                    val archiveEntryName = archiveEntry.path.replace('\\', '/')
                    val fileName = getEntryFileName(archiveEntryName)
                    if (fileName in pakIndexMap) {
                        ConsoleColorPrinter.warning(
                            t(
                                "TOOLS_SAME_FILE_NAME_WARNING",
                                fileName,
                                archiveEntryName,
                                pakIndexMap[fileName]?.archiveEntryName
                            )
                        )
                    }
                    pakIndexMap[fileName] = BaseFile(fileName, archiveEntryName, archiveEntry.itemIndex, pakName)
                }
            }
        }
        return pakIndexMap
    }

    /**
     * Extract the content of the specified file from the base MOD (with cache optimization)
     *
     * @param entryFilePath Relative path of the file in the base MOD
     * @return File content, or null if the file does not exist
     */
    fun extractFileContent(entryFilePath: String): String? {
        if (!isLoaded) {
            return null
        }
        return getCachedFile(entryFilePath)?.content?.ifEmpty { null }
    }

    /**
     * 原版文件的编码（按 BOM 判断），合并结果按这个编码写回
     *
     * @param entryFilePath Relative path of the file in the base MOD
     * @return 原版文件的编码，原版没有这个文件时返回 null
     */
    fun getFileEncoding(entryFilePath: String): TextEncoding? {
        return getCachedFile(entryFilePath)?.takeIf { it.content.isNotEmpty() }?.encoding
    }

    private fun getCachedFile(entryFilePath: String): CachedBaseFile? {
        if (!isLoaded) {
            return null
        }
        val fileName = getEntryFileName(entryFilePath)
        val baseFile = indexedBaseModFileMap[fileName] ?: return null

        val fileEntryName = baseFile.archiveEntryName
        val cached = fileContentCache.get(fileEntryName)
        if (cached != null) {
            return cached
        }
        //解压出来的文件放入缓存中，下次再取不用去读硬盘
        val extractedFile = extractFileFromPak(baseFile.basePakName, baseFile)
        fileContentCache.put(fileEntryName, extractedFile)
        return extractedFile
    }

    /**
     * Extract the specified file from the PAK file and cache the content and hash in memory
     */
    private fun extractFileFromPak(basePakName: String, entryBaseFile: BaseFile): CachedBaseFile {
        val inArchive = zipFileConnections[basePakName] ?: throw IOException(t("BASE_MOD_FILE_NOT_FOUND", basePakName))
        ByteArrayOutputStream().use { os ->
            inArchive.extractSlow(entryBaseFile.archiveEntryIndex) { data ->
                os.write(data)
                data.size
            }
            // 原版文件按 BOM 解码，不合法的字节用替换字符代替（和原来 toString(UTF_8) 一样不会抛异常）
            (val text, val encoding) = TextCodex.decode(os.toByteArray(), strict = false)
            return CachedBaseFile(text, encoding)
        }
    }

    /**
     * Check whether the file path in the MOD is correct
     *
     * @param fileEntryName MOD file path
     */
    fun hasPathConflict(fileEntryName: String): Boolean {
        if (!isLoaded) {
            return false
        }
        val fileName = getEntryFileName(fileEntryName)
        val baseFile = indexedBaseModFileMap[fileName] ?: return false
        // Sometimes files not belonging to the mod are added to the pak. If found empty, it's not a file supported by the original mod.
        val correctPath = baseFile.archiveEntryName
        return !correctPath.equals(fileEntryName, ignoreCase = true)
    }

    /**
     * Get the suggested corrected path
     *
     * @param filePath Relative path of the file to check
     * @return If a file with the same name exists, return the correct path in the base MOD; otherwise return null
     */
    fun getSuggestedPath(filePath: String): String? {
        if (!isLoaded) {
            return null
        }
        val fileName = getEntryFileName(filePath)
        return indexedBaseModFileMap[fileName]?.archiveEntryName
    }

    /**
     * Get the parsed syntax tree node from the base MOD, with cache mechanism
     *
     * @param fileEntryName Full path of the file in the archive
     * @param parseFunction Function used to parse the syntax tree
     * @return Parse result, or null if the file does not exist
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : BaseTreeNode> parseForm(
        fileEntryName: String,
        parseFunction: (String) -> ParsedResult<T>
    ): ParsedResult<T>? {
        val entryFileName = getEntryFileName(fileEntryName)
        val canonicalEntryName = indexedBaseModFileMap[entryFileName]?.archiveEntryName ?: fileEntryName

        val cached = astTreeCache.get(canonicalEntryName)
        if (cached != null) {
            return cached as ParsedResult<T>
        }
        val content = extractFileContent(canonicalEntryName) ?: return null
        val result = parseFunction(content)
        astTreeCache.put(canonicalEntryName, result)
        return result
    }

    /**
     * Clear memory cache and close ZipFile connections
     * It is recommended to call this method to release resources after merging is complete
     */
    override fun close() {
        // 每个连接单独关，一个关失败（7z 抛的是 SevenZipException）不影响其余的
        if (::zipFileConnections.isInitialized) {
            zipFileConnections.forEach { [pakName, inArchive] -> closeQuietly(pakName) { inArchive.close() } }
        }
        archiveStreams.forEach { inStream -> closeQuietly("file stream") { inStream.close() } }
        archiveStreams.clear()
        fileContentCache.clear()
        astTreeCache.clear()
    }

    private inline fun closeQuietly(name: String, action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            ConsoleColorPrinter.warning("Failed to close archive connection $name: " + e.message)
        }
    }
}
