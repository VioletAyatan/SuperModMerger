package ankol.mod.merger.core

import ankol.mod.merger.api.AssetConflictResolver
import ankol.mod.merger.api.ColorPrinter
import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.api.PakVariantSelector
import ankol.mod.merger.api.console.ConsoleAssetConflictResolver
import ankol.mod.merger.api.console.ConsolePakVariantSelector
import ankol.mod.merger.core.files.InMemoryArchiveFile
import ankol.mod.merger.constants.ErrorLevel
import ankol.mod.merger.core.files.ExtractedArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.domain.MergingModInfo
import ankol.mod.merger.mergers.MergerFactory
import ankol.mod.merger.rules.DeletionPolicy
import ankol.mod.merger.rules.MergeRules
import ankol.mod.merger.tools.*
import ankol.mod.merger.tools.Localizations.t
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories

/**
 * File Merger Engine - Core logic for executing mod merging operations
 * @param mergeableMods List of mods to merge (.pak file paths)
 * @param outputPath Final output .pak file path
 * @param basePakDirPath Base mod file path (can be null)
 * @param conflictStrategy 冲突解决策略（默认控制台交互）
 * @param assetConflictResolver 资源冲突解决策略（默认控制台交互）
 * @param pakVariantSelector 同一 MOD 里多个 pak 重叠时的选择方式（默认控制台交互）
 * @author Ankol
 */
class FileMergerEngine(
    private val mergeableMods: List<MergingModInfo>,
    private val outputPath: Path,
    private val basePakDirPath: Path,
    private val conflictStrategy: ConflictResolver = CliConflictResolver,
    private val assetConflictResolver: AssetConflictResolver = ConsoleAssetConflictResolver,
    /**
     * 日志打印器
     */
    private val colorPrinter: ColorPrinter = ConsoleColorPrinter,
    /**
     * 节点删除决策策略
     */
    private val deletionPolicy: DeletionPolicy = MergeRules.builtinPolicy,
    /**
     * 同一 MOD 里多个 pak 有相同路径文件时的选择方式（默认控制台交互）
     */
    private val pakVariantSelector: PakVariantSelector = ConsolePakVariantSelector,
) {
    private val log = logger()

    /**
     * Runtime temporary file storage directory
     */
    private val tempDir = Path(Tools.tempDir, "SuperModMergerTemp")

    private val baseModManager = BaseModManager(basePakDirPath)
    private val modExtractor = ModExtractor(mergeableMods, tempDir, baseModManager, pakVariantSelector)

    // Statistics
    private var mergedCount = 0 // Successfully merged files (no conflicts)
    private var totalProcessed = 0 // Total files processed
    private var pathCorrectionCount = 0 // Number of path corrections
    private var deletedNodeCount = 0 // SCR nodes deleted by rules / user choice
    private var restoredNodeCount = 0 // SCR nodes missing from mods but restored

    /**
     * Execute merge operation
     */
    fun merge() {
        // Print initial information
        colorPrinter.cyan(t("ENGINE_TITLE"))
        if (mergeableMods.isEmpty()) {
            colorPrinter.error(t("ENGINE_NO_MODS_FOUND"))
            return
        }
        colorPrinter.cyan(t("ENGINE_FOUND_MODS_TO_MERGE", mergeableMods.size))
        for ((index, modInfo) in mergeableMods.withIndex()) {
            colorPrinter.cyan("${index + 1}. ${modInfo.modName}")
        }
        // Start merge
        try {
            // Clean up temporary directory to prevent residual files
            Tools.deleteRecursively(tempDir)
            // Extract all mod files
            val extraction = modExtractor.extractAllMods()
            pathCorrectionCount += extraction.pathCorrectionCount
            val mergedDir = tempDir.resolve("merged")
            mergedDir.createDirectories()
            // Start merging files
            mergeAllFiles(extraction.groupedFiles, mergedDir)
            // Merge complete, package the result
            colorPrinter.cyan(t("ENGINE_CREATING_MERGED_PAK"))
            PakManager.createPak(mergedDir, outputPath)
            colorPrinter.success(t("ENGINE_MERGED_PAK_CREATED", outputPath))
            // Print statistics
            printStatistics()
        } catch (e: Exception) {
            log.error(e.message, e)
            throw e
        } finally {
            baseModManager.close()
            cleanupTempDir()
        }
    }

    /**
     * Process all files (merge or copy)
     */
    private fun mergeAllFiles(groupedModFiles: Collection<ModExtractor.GroupedModFile>, mergedDir: Path) {
        colorPrinter.cyan(t("ENGINE_PROCESSING_FILES"))
        val globalFixActive = GlobalMergingStrategy.activeMode == GlobalMergingStrategy.GLOBAL_FIX_MODE
        if (globalFixActive) {
            colorPrinter.debug(t("ENGINE_GLOBAL_FIX_ENABLED"))
        }
        var fileIndex = 0
        for ((fileEntryName, fileSources) in groupedModFiles) {
            fileIndex++
            totalProcessed++
            try {
                // Single file processing
                if (fileSources.size == 1) {
                    if (globalFixActive) {
                        mergeSingleFile(fileEntryName, fileSources.first(), mergedDir) // Enable this for stress testing
                    } else {
                        Tools.zeroCopy(fileSources.first().safeGetFilePath(), mergedDir.resolve(fileEntryName))
                    }
                } else {
                    // Exists in multiple mods, need to merge
                    mergeFiles(fileEntryName, fileSources, mergedDir)
                }
            } catch (e: Exception) {
                log.error(e.message, e)
            }
        }
    }

    /**
     * Process single file (may need to compare with base mod if available)
     *
     * @param relPath         Relative file path
     * @param fileCurrent     File source
     * @param mergedOutputDir Merged output directory
     */
    private fun mergeSingleFile(relPath: String, fileCurrent: ExtractedArchiveFile, mergedOutputDir: Path) {
        try {
            if (baseModManager.isLoaded) {
                val vanillaFileContent = baseModManager.extractFileContent(relPath)
                if (vanillaFileContent != null) {
                    val context = MergeContext(baseModManager, conflictStrategy, deletionPolicy = deletionPolicy)
                    val merger = MergerFactory.getMerger(relPath, context, vanillaFileContent)
                        ?.takeIf { it.countSyntaxErrors(vanillaFileContent) == 0 } // 原版本身解析不了时直接用 MOD 文件

                    if (merger != null) {
                        val fileName = Tools.getEntryFileName(relPath)
                        val fileBase = InMemoryArchiveFile(fileName, relPath, mutableListOf("data0.pak"), vanillaFileContent)

                        context.configure(
                            relPath,
                            "data0.pak",
                            fileCurrent.getFirstArchiveFileName(),
                            true
                        )

                        val mergeResult = merger.merge(fileBase, fileCurrent)
                        val mergedContent = mergeResult.mergedContent

                        // Write merge result, in the vanilla file's encoding
                        val encoding = baseModManager.getFileEncoding(relPath) ?: fileCurrent.getEncoding()
                        TextCodec.write(mergedOutputDir.resolve(relPath), mergedContent, encoding)

                        this.mergedCount++
                        collectNodeStatistics(context)
                        colorPrinter.success(t("ENGINE_MERGE_SUCCESS", merger.context.currentFileName))
                        return
                    }
                }
            }
            Tools.zeroCopy(fileCurrent.safeGetFilePath(), mergedOutputDir.resolve(relPath))
        } catch (e: Exception) {
            Tools.zeroCopy(fileCurrent.safeGetFilePath(), mergedOutputDir.resolve(relPath))
            log.error(
                "Processing file '${relPath}' error. Reason: ${e.message}. Fallback to original file: ${fileCurrent.fileName}",
                e
            )
            ErrorReporter.addErrorReport(
                fileCurrent.getFirstArchiveFileName(),
                relPath,
                t("ERROR_FILE_MERGE_FAILED", e.message)
            )
        }
    }

    /**
     * Merge multiple files with the same name
     * Perform sequential merge for mods
     *
     * @param relPath     Relative file path of the current merge
     * @param fileSources Sources of files with the same name to be merged
     * @param mergedDir   Merged output directory
     */
    private fun mergeFiles(relPath: String, fileSources: MutableList<ExtractedArchiveFile>, mergedDir: Path) {
        // First check if file contents (hash values) and sizes are the same
        if (areAllFilesIdentical(fileSources)) {
            // All files are identical, use the first one directly
            Tools.zeroCopy(fileSources.first().safeGetFilePath(), mergedDir.resolve(relPath))
            return
        }

        val context = MergeContext(baseModManager, conflictStrategy, deletionPolicy = deletionPolicy)
        val vanillaFileContent: String? = if (baseModManager.isLoaded) baseModManager.extractFileContent(relPath) else null
        // Get the appropriate merger; the content decides too (some .scr files are really JSON)
        val merger = MergerFactory.getMerger(relPath, context, vanillaFileContent ?: fileSources.first().getContent())

        // Unsupported file types, let user choose which file to use
        if (merger == null) {
            assetConflictResolver.chooseAsset(relPath, fileSources, mergedDir)
            return
        }

        // 原版文件本身就解析不了（二进制、YAML 等），没法做三方合并，也让用户选
        if (vanillaFileContent != null && merger.countSyntaxErrors(vanillaFileContent) > 0) {
            colorPrinter.warning(t("ENGINE_VANILLA_UNPARSABLE", relPath))
            ErrorReporter.addErrorReport(
                ErrorLevel.WARNING,
                "data0.pak",
                relPath,
                t("ENGINE_VANILLA_UNPARSABLE_REASON")
            )
            assetConflictResolver.chooseAsset(relPath, fileSources, mergedDir)
            return
        }

        var activeModName = fileSources.first().getFirstArchiveFileName()
        try {
            var accumulatedContent = ""
            // Support merge, start processing merge logic
            colorPrinter.cyan(t("ENGINE_MERGING_FILE", relPath, fileSources.size))

            val fileName = Tools.getEntryFileName(relPath)

            // Sequential merge: use data0.pak as reference if exists, then sequentially merge each mod
            for ((i, fileCurrent) in fileSources.withIndex()) {
                val currentModName = fileCurrent.getFirstArchiveFileName()
                activeModName = currentModName

                // First mod: if data0.pak reference file exists, use it as base to merge with the first mod
                if (i == 0) {
                    if (vanillaFileContent != null) {
                        val fileBase = InMemoryArchiveFile(fileName, relPath, mutableListOf("data0.pak"), vanillaFileContent)

                        context.configure(
                            relPath,
                            "data0.pak",
                            currentModName,
                            true
                        )

                        val result = merger.merge(fileBase, fileCurrent)
                        accumulatedContent = result.mergedContent
                    } else {
                        // No data0.pak reference file, use the first mod's content directly
                        accumulatedContent = fileCurrent.getContent()
                    }
                } else {
                    // Subsequent mods, merge with current merge result
                    val previousSource = fileSources[i - 1]
                    val previousModName = previousSource.getFirstArchiveFileName()

                    // Perform merge - using real MOD archive name
                    val fileBase = InMemoryArchiveFile(fileName, relPath, mutableListOf(previousModName), accumulatedContent)

                    context.configure(
                        relPath,
                        previousModName,
                        currentModName,
                        false
                    )

                    val result = merger.merge(fileBase, fileCurrent)
                    accumulatedContent = result.mergedContent
                }
            }

            // Write final merge result, in the vanilla file's encoding (or the first mod's when there is no vanilla file)
            val encoding = baseModManager.getFileEncoding(relPath) ?: fileSources.first().getEncoding()
            TextCodec.write(mergedDir.resolve(relPath), accumulatedContent, encoding)

            this.mergedCount++
            collectNodeStatistics(context)
            colorPrinter.success(t("ENGINE_MERGE_SUCCESS", merger.context.currentFileName))
        } catch (e: Exception) {
            // TODO: Adjust the strategy for merge failures here, currently using the last mod's version when failing
            val lastSource: ExtractedArchiveFile = fileSources.last()
            Tools.zeroCopy(lastSource.safeGetFilePath(), mergedDir.resolve(relPath))
            log.error("Failed to merge file '{}': {}", relPath, e.message)
            ErrorReporter.addErrorReport(
                activeModName,
                relPath,
                t("ERROR_FILE_MERGE_FAILED", e.message)
            )
        }
    }


    /**
     * Check if multiple files have identical content
     */
    private fun areAllFilesIdentical(fileSources: MutableList<ExtractedArchiveFile>): Boolean {
        if (fileSources.size <= 1) {
            return true
        }
        val first = fileSources.first()
        for (i in 1 until fileSources.size) {
            if (!PakManager.areFilesIdentical(first, fileSources[i])) {
                return false
            }
        }
        return true
    }

    private fun collectNodeStatistics(context: MergeContext) {
        deletedNodeCount += context.deletedNodeCount
        restoredNodeCount += context.restoredNodeCount
    }

    /**
     * Print merge statistics
     */
    private fun printStatistics() {
        colorPrinter.cyan("\n{}", "=".repeat(75))
        colorPrinter.cyan(t("ENGINE_STATISTICS_TITLE"))
        colorPrinter.cyan(t("ENGINE_TOTAL_FILES_PROCESSED", totalProcessed))
        colorPrinter.success(t("ENGINE_MERGED_NO_CONFLICTS", mergedCount))
        if (pathCorrectionCount > 0) {
            colorPrinter.success(t("ENGINE_PATH_CORRECTIONS_APPLIED", pathCorrectionCount))
        }
        if (deletedNodeCount > 0 || restoredNodeCount > 0) {
            colorPrinter.success(t("ENGINE_NODE_DELETION_STATISTICS", deletedNodeCount, restoredNodeCount))
        }
        ErrorReporter.printErrors()
        colorPrinter.cyan("{}", "=".repeat(75))
    }

    /**
     * Clean up temporary files
     */
    private fun cleanupTempDir() {
        Tools.deleteRecursively(tempDir)
    }
}
