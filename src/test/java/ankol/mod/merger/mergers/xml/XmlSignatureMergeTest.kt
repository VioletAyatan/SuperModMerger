package ankol.mod.merger.mergers.xml

import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseModManager
import ankol.mod.merger.core.files.InMemoryArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.DeletionRecord
import ankol.mod.merger.tools.Tools
import org.junit.After
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * XML 元素签名的合并测试：签名不能包含兄弟下标，也不能包含会被 MOD 修改的属性值。
 *
 * 夹具仿照行为树 XML 的写法（大量没有属性的 `<Sequence>`、`<Selector>`，以及只有 `m_Name`、`m_Value` 的 `<Param>`），
 * 内容是手写的，不含游戏文件。
 */
class XmlSignatureMergeTest {
    private val relPath = "ai/behaviortree/signature_test.xml"
    private val tempDirs = mutableListOf<Path>()
    private val managers = mutableListOf<BaseModManager>()

    /**
     * 所有冲突都选择当前 MOD，并记录被询问的冲突
     */
    private class TestResolver : ConflictResolver {
        val asked = mutableListOf<ConflictRecord>()

        override fun resolveConflict(conflicts: MutableList<ConflictRecord>) {
            for (conflict in conflicts) {
                if (conflict.userChoice == null) {
                    asked += conflict
                    conflict.userChoice = UserChoice.MERGE_MOD
                }
            }
        }

        override fun resolveDeletionConflicts(deletions: MutableList<DeletionRecord>) {
            for (deletion in deletions) {
                deletion.userChoice = UserChoice.MERGE_MOD
            }
        }
    }

    @After
    fun cleanup() {
        managers.forEach { manager: BaseModManager -> manager.close() }
        tempDirs.forEach { dir: Path -> runCatching { Tools.deleteRecursively(dir) } }
    }

    /**
     * 与 FileMergerEngine 相同的顺序：先原版 + mod1，再依次合并后续 MOD
     *
     * @param vanilla 原版文件内容
     * @param mods 依次合并的 MOD 文件内容
     * @param resolver 冲突处理器
     * @return 合并结果
     */
    private fun mergeChain(vanilla: String, mods: List<String>, resolver: TestResolver = TestResolver()): String {
        val sourceDir = Files.createTempDirectory("smm_xml_signature_test_")
        tempDirs.add(sourceDir)
        ZipOutputStream(Files.newOutputStream(sourceDir.resolve("data0.pak"))).use { zip: ZipOutputStream ->
            zip.putNextEntry(ZipEntry(relPath))
            zip.write(vanilla.toByteArray())
            zip.closeEntry()
        }
        val baseModManager = BaseModManager(sourceDir)
        managers.add(baseModManager)
        val context = MergeContext(baseModManager, resolver)
        var accumulated = vanilla
        var accumulatedName = "data0.pak"
        mods.forEachIndexed { index, mod: String ->
            val modName = "mod${index + 1}.pak"
            context.configure(relPath, accumulatedName, modName, index == 0)
            accumulated = TechlandXmlFileMerger(context).merge(
                InMemoryArchiveFile("signature_test.xml", relPath, mutableListOf(accumulatedName), accumulated),
                InMemoryArchiveFile("signature_test.xml", relPath, mutableListOf(modName), mod),
            ).mergedContent
            accumulatedName = modName
        }
        return accumulated
    }

    /**
     * 在 [text] 中把 [old] 替换为 [new]，[old] 必须恰好出现一次
     */
    private fun edit(text: String, old: String, new: String): String {
        assertEquals(1, text.count(old), "'$old' 应恰好出现一次")
        return text.replace(old, new)
    }

    private fun String.count(part: String): Int {
        return split(part).size - 1
    }

    private val tree = """
        <BehaviorTree m_ContextType="ai">
            <Sequence>
                <Cnd_HasBBValue m_Key="#target"/>
                <Selector>
                    <Act_Attack m_Type="Light"/>
                    <Act_Idle m_Type="Stand"/>
                </Selector>
            </Sequence>
            <Sequence>
                <Cnd_IsTargetInVehicle m_Target="#target" m_Invert="true"/>
                <Act_Idle m_Type="Crouch"/>
            </Sequence>
        </BehaviorTree>
    """.trimIndent()

    private val params = """
        <Profile>
            <Param m_Name="Health" m_Value="100"/>
            <Param m_Name="Speed" m_Value="1.0"/>
            <Param m_Name="Range" m_Value="5"/>
        </Profile>
    """.trimIndent()

    @Test
    fun elementInsertedBeforeAttributeLessSiblingsDoesNotDuplicateThem() {
        val probe = "<Selector><Opr_Probe/></Selector>\n    "
        val mod = edit(tree, "<Sequence>\n        <Cnd_HasBBValue", "$probe<Sequence>\n        <Cnd_HasBBValue")
        val merged = mergeChain(tree, listOf(mod))
        assertEquals(2, merged.count("<Sequence>"), merged)
        assertEquals(mod, merged)
    }

    @Test
    fun elementInsertedBetweenAttributeLessSiblingsKeepsALaterChangeInPlace() {
        val inserted = edit(tree, "    </Sequence>\n    <Sequence>", "    </Sequence>\n    <Sequence>\n        <Opr_Probe/>\n    </Sequence>\n    <Sequence>")
        val crouchToProne = edit(tree, "m_Type=\"Crouch\"", "m_Type=\"Prone\"")
        val expected = edit(inserted, "m_Type=\"Crouch\"", "m_Type=\"Prone\"")
        assertEquals(expected, mergeChain(tree, listOf(inserted, crouchToProne)))
        assertEquals(expected, mergeChain(tree, listOf(crouchToProne, inserted)))
    }

    @Test
    fun changedValueOfAnElementWithoutKeyAttributeReplacesTheOldOne() {
        val mod = edit(tree, "m_Invert=\"true\"", "m_Invert=\"false\"")
        val merged = mergeChain(tree, listOf(mod))
        assertEquals(mod, merged)
    }

    @Test
    fun paramValuesChangedByTwoModsAreBothKept() {
        val health = edit(params, "m_Value=\"100\"", "m_Value=\"250\"")
        val range = edit(params, "m_Value=\"5\"", "m_Value=\"8\"")
        val expected = edit(health, "m_Value=\"5\"", "m_Value=\"8\"")
        val resolver = TestResolver()
        assertEquals(expected, mergeChain(params, listOf(health, range), resolver))
        assertEquals(expected, mergeChain(params, listOf(range, health)))
        assertTrue(resolver.asked.isEmpty(), "不应询问：${resolver.asked.map { it.signature }}")
    }

    @Test
    fun sameParamChangedDifferentlyByTwoModsIsAsked() {
        val first = edit(params, "m_Value=\"1.0\"", "m_Value=\"1.5\"")
        val second = edit(params, "m_Value=\"1.0\"", "m_Value=\"2.0\"")
        val resolver = TestResolver()
        assertEquals(second, mergeChain(params, listOf(first, second), resolver))
        assertEquals(1, resolver.asked.size)
    }

    @Test
    fun paramAddedByAModIsInsertedWithTheSameIndent() {
        val mod = edit(params, "    <Param m_Name=\"Range\"", "    <Param m_Name=\"Armor\" m_Value=\"3\"/>\n    <Param m_Name=\"Range\"")
        assertEquals(mod, mergeChain(params, listOf(mod)))
    }

    @Test
    fun elementAddedBeforeTheFirstChildStaysAtTheTop() {
        val mod = edit(params, "<Profile>\n", "<Profile>\n    <Param m_Name=\"Armor\" m_Value=\"3\"/>\n")
        assertEquals(mod, mergeChain(params, listOf(mod)))
    }

    @Test
    fun changedTextOfALeafElementIsMerged() {
        val vanilla = "<languages>\n    <default>English</default>\n    <fallback>English</fallback>\n</languages>"
        val first = edit(vanilla, "<default>English</default>", "<default>Polish</default>")
        val second = edit(vanilla, "<fallback>English</fallback>", "<fallback>German</fallback>")
        val expected = edit(first, "<fallback>English</fallback>", "<fallback>German</fallback>")
        assertEquals(first, mergeChain(vanilla, listOf(first)))
        assertEquals(expected, mergeChain(vanilla, listOf(first, second)))
    }

    @Test
    fun commentInsideALeafElementIsNotAChange() {
        val vanilla = "<languages>\n    <default>English</default>\n</languages>"
        val mod = edit(vanilla, "<default>English</default>", "<default>English<!-- note --></default>")
        assertEquals(vanilla, mergeChain(vanilla, listOf(mod)))
    }
}
