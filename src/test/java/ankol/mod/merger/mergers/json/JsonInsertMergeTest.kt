package ankol.mod.merger.mergers.json

import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseModManager
import ankol.mod.merger.core.files.InMemoryArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.DeletionRecord
import ankol.mod.merger.tools.Tools
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals

/**
 * JSON 新增键的插入位置和逗号。
 */
class JsonInsertMergeTest {
    private val relPath = "data/probe/insert_test.json"
    private val tempDirs = mutableListOf<Path>()
    private val managers = mutableListOf<BaseModManager>()

    /**
     * 冲突一律采用新 MOD，删除询问一律保留
     */
    private class AcceptingResolver : ConflictResolver {
        override fun resolveConflict(conflicts: MutableList<ConflictRecord>) {
            for (conflict in conflicts) {
                conflict.userChoice = UserChoice.MERGE_MOD
            }
        }

        override fun resolveDeletionConflicts(deletions: MutableList<DeletionRecord>) {
            for (deletion in deletions) {
                deletion.userChoice = UserChoice.BASE_MOD
            }
        }
    }

    @After
    fun cleanup() {
        managers.forEach { manager: BaseModManager -> manager.close() }
        tempDirs.forEach { dir: Path -> runCatching { Tools.deleteRecursively(dir) } }
    }

    /**
     * 原版 + 依次合并的 MOD
     */
    private fun mergeChain(vanilla: String, mods: List<String>): String {
        val sourceDir = Files.createTempDirectory("smm_json_insert_test_")
        tempDirs.add(sourceDir)
        ZipOutputStream(Files.newOutputStream(sourceDir.resolve("data0.pak"))).use { zip: ZipOutputStream ->
            zip.putNextEntry(ZipEntry(relPath))
            zip.write(vanilla.toByteArray())
            zip.closeEntry()
        }
        val baseModManager = BaseModManager(sourceDir)
        managers.add(baseModManager)
        val context = MergeContext(baseModManager, AcceptingResolver())
        var accumulated = vanilla
        var accumulatedName = "data0.pak"
        mods.forEachIndexed { index, mod: String ->
            val modName = "mod${index + 1}.pak"
            context.configure(relPath, accumulatedName, modName, index == 0)
            accumulated = TechlandJsonFileMerger(context).merge(
                InMemoryArchiveFile("insert_test.json", relPath, mutableListOf(accumulatedName), accumulated),
                InMemoryArchiveFile("insert_test.json", relPath, mutableListOf(modName), mod),
            ).mergedContent
            accumulatedName = modName
        }
        return accumulated
    }

    /**
     * 解析为树后比较，只看内容不看格式；解析失败说明输出不是合法 JSON
     */
    private fun assertSameJson(expected: String, actual: String) {
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(actual), actual)
    }

    private val vanilla = "{\n  \"b\": 1,\n  \"c\": 2\n}"

    @Test
    fun keyAddedBeforeTheFirstKeyKeepsTheJsonValid() {
        val mod = "{\n  \"a\": 0,\n  \"b\": 1,\n  \"c\": 2\n}"
        val merged = mergeChain(vanilla, listOf(mod))
        assertSameJson(mod, merged)
        assertEquals(mod, merged)
    }

    @Test
    fun twoKeysAddedBeforeTheFirstKeyKeepTheirOrder() {
        val mod = "{\n  \"a\": 0,\n  \"a2\": 0,\n  \"b\": 1,\n  \"c\": 2\n}"
        val merged = mergeChain(vanilla, listOf(mod))
        assertEquals(mod, merged)
    }

    @Test
    fun keysAddedToAnEmptyObjectAreSeparated() {
        val mod = "{\n  \"x\": {\n    \"a\": 1,\n    \"b\": 2\n  }\n}"
        val merged = mergeChain("{\n  \"x\": {}\n}", listOf(mod))
        assertSameJson(mod, merged)
    }

    @Test
    fun keyAddedAfterAnExistingKeyUsesItsIndent() {
        val mod = "{\n  \"b\": 1,\n  \"b2\": 5,\n  \"c\": 2\n}"
        val merged = mergeChain(vanilla, listOf(mod))
        assertEquals(mod, merged)
    }

    @Test
    fun keyAddedToACrlfFileUsesCrlf() {
        val crlf = vanilla.replace("\n", "\r\n")
        val first = "{\r\n  \"a\": 0,\r\n  \"b\": 1,\r\n  \"c\": 2\r\n}"
        val second = "{\r\n  \"b\": 1,\r\n  \"b2\": 5,\r\n  \"c\": 2\r\n}"
        val expected = "{\r\n  \"a\": 0,\r\n  \"b\": 1,\r\n  \"b2\": 5,\r\n  \"c\": 2\r\n}"
        assertEquals(expected, mergeChain(crlf, listOf(first, second)))
    }
}
