package ankol.mod.merger.mergers.xml

import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseModManager
import ankol.mod.merger.core.files.InMemoryArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.DeletionRecord
import ankol.mod.merger.rules.MergeRules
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
 * 消光1 用 <prop n="名称" v="值"/> 记录数值，并且兄弟元素的签名会重复（default_levels.xml 顶层有 30 个 <level id="1">）。
 * 签名相同的兄弟元素在能视为原地修改时按位置配对，有新增、删除或替换时按内容配对（见 RepeatedSiblingAligner）。
 */
class XmlRepeatedSiblingsMergeTest {
    private val relPath = "scripts/skills/levels_test.xml"
    private val tempDirs = mutableListOf<Path>()
    private val managers = mutableListOf<BaseModManager>()

    /**
     * 所有冲突都选择当前 MOD，并记录被询问的冲突
     */
    private class TestResolver : ConflictResolver {
        val asked = mutableListOf<ConflictRecord>()

        override fun resolveConflict(conflicts: MutableList<ConflictRecord>) {
            conflicts.filter { it.userChoice == null }.forEach { asked.add(it) }
            conflicts.forEach { it.userChoice = UserChoice.MERGE_MOD }
        }

        override fun resolveDeletionConflicts(deletions: MutableList<DeletionRecord>) {
            deletions.forEach { it.userChoice = UserChoice.MERGE_MOD }
        }
    }

    @After
    fun cleanup() {
        managers.forEach { it.close() }
        tempDirs.forEach { runCatching { Tools.deleteRecursively(it) } }
    }

    private fun newContext(vanillaEntry: String, vanilla: String, resolver: TestResolver, rules: String = "{}"): MergeContext {
        val sourceDir = Files.createTempDirectory("smm_xml_repeated_test_")
        tempDirs.add(sourceDir)
        ZipOutputStream(Files.newOutputStream(sourceDir.resolve("data0.pak"))).use { zip ->
            zip.putNextEntry(ZipEntry(vanillaEntry))
            zip.write(vanilla.toByteArray())
            zip.closeEntry()
        }
        val baseModManager = BaseModManager(sourceDir)
        managers.add(baseModManager)
        val policy = MergeRules.buildPolicy(listOf("test" to MergeRules.parse(rules, "test")))
        return MergeContext(baseModManager, resolver, deletionPolicy = policy)
    }

    private fun merge(context: MergeContext, accumulatedName: String, accumulated: String, modName: String, mod: String, first: Boolean): String {
        context.configure(relPath, accumulatedName, modName, first)
        return TechlandXmlFileMerger(context).merge(
            InMemoryArchiveFile("levels_test.xml", relPath, mutableListOf(accumulatedName), accumulated),
            InMemoryArchiveFile("levels_test.xml", relPath, mutableListOf(modName), mod),
        ).mergedContent
    }

    /**
     * 与 FileMergerEngine 相同的顺序：先原版 + mod1，再依次合并后续 MOD
     */
    private fun mergeChain(vanilla: String, mods: List<String>, resolver: TestResolver = TestResolver(), rules: String = "{}"): String {
        val context = newContext(relPath, vanilla, resolver, rules)
        var accumulated = vanilla
        var accumulatedName = "data0.pak"
        mods.forEachIndexed { index, modContent ->
            val modName = "mod${index + 1}.pak"
            accumulated = merge(context, accumulatedName, accumulated, modName, modContent, index == 0)
            accumulatedName = modName
        }
        return accumulated
    }

    private fun String.withoutWhitespace() = filterNot(Char::isWhitespace)

    private fun String.count(part: String) = split(part).size - 1

    private fun level(points: Int) = "    <level id=\"1\">\n        <prop n=\"SkillPoints\" v=\"$points\"/>\n    </level>\n"

    private val vanilla = """
        <skills>
            <level id="1">
                <prop n="SkillPoints" v="1"/>
            </level>
            <level id="1">
                <prop n="SkillPoints" v="2"/>
            </level>
            <level id="1">
                <prop n="SkillPoints" v="3"/>
            </level>
            <prop n="Speed" v="1.0"/>
            <prop n="Jump" v="1.0"/>
        </skills>
    """.trimIndent()

    private val fasterSpeed = vanilla.replace("<prop n=\"Speed\" v=\"1.0\"/>", "<prop n=\"Speed\" v=\"2.0\"/>")

    @Test
    fun propsAreMatchedByN() {
        val higherJump = vanilla.replace("<prop n=\"Jump\" v=\"1.0\"/>", "<prop n=\"Jump\" v=\"3.0\"/>")
        val expected = fasterSpeed.replace("<prop n=\"Jump\" v=\"1.0\"/>", "<prop n=\"Jump\" v=\"3.0\"/>")
        assertEquals(expected, mergeChain(vanilla, listOf(fasterSpeed, higherJump)))
        assertEquals(expected, mergeChain(vanilla, listOf(higherJump, fasterSpeed)))
    }

    @Test
    fun changeInTheSecondOfRepeatedSiblingsIsMerged() {
        val secondLevel = vanilla.replace("<prop n=\"SkillPoints\" v=\"2\"/>", "<prop n=\"SkillPoints\" v=\"20\"/>")
        val expected = fasterSpeed.replace("<prop n=\"SkillPoints\" v=\"2\"/>", "<prop n=\"SkillPoints\" v=\"20\"/>")
        assertEquals(expected, mergeChain(vanilla, listOf(secondLevel, fasterSpeed)))
        assertEquals(expected, mergeChain(vanilla, listOf(fasterSpeed, secondLevel)))
    }

    @Test
    fun insertedRepeatedSiblingIsAddedAndLaterChangesStayInPlace() {
        val inserted = vanilla.replace(level(2), level(9) + level(2))
        val thirdLevel = vanilla.replace("<prop n=\"SkillPoints\" v=\"3\"/>", "<prop n=\"SkillPoints\" v=\"30\"/>")
        val expected = inserted.replace("<prop n=\"SkillPoints\" v=\"3\"/>", "<prop n=\"SkillPoints\" v=\"30\"/>")
        assertTrue(inserted.count("<level") == 4 && thirdLevel != vanilla)
        for (merged in listOf(mergeChain(vanilla, listOf(inserted, thirdLevel)), mergeChain(vanilla, listOf(thirdLevel, inserted)))) {
            assertEquals(expected.withoutWhitespace(), merged.withoutWhitespace())
        }
    }

    @Test
    fun sameNumberOfSiblingsIsPairedByPosition() {
        // 没有新增或删除：即使某个 level 变成了相邻 level 原来的内容，每个 level 仍是原来那个
        val shifted = vanilla.replace("v=\"3\"/>", "v=\"4\"/>").replace("v=\"2\"/>", "v=\"3\"/>").replace("v=\"1\"/>", "v=\"2\"/>")
        assertTrue(shifted.count("<level") == 3 && "v=\"1\"/>" !in shifted)
        assertEquals(shifted, mergeChain(vanilla, listOf(shifted)))
        val expected = shifted.replace("<prop n=\"Speed\" v=\"1.0\"/>", "<prop n=\"Speed\" v=\"2.0\"/>")
        assertEquals(expected, mergeChain(vanilla, listOf(shifted, fasterSpeed)))
        assertEquals(expected, mergeChain(vanilla, listOf(fasterSpeed, shifted)))
    }

    @Test
    fun changeNextToARemovedSiblingLandsOnTheRightOne() {
        val thirdLevel = vanilla.replace("<prop n=\"SkillPoints\" v=\"3\"/>", "<prop n=\"SkillPoints\" v=\"30\"/>")
        val withoutSecond = vanilla.replace(level(2), "")
        assertTrue(withoutSecond.count("<level") == 2)
        assertEquals(thirdLevel, mergeChain(vanilla, listOf(thirdLevel, withoutSecond)))
        assertEquals(thirdLevel, mergeChain(vanilla, listOf(withoutSecond, thirdLevel)))
    }

    @Test
    fun siblingChangedByTheModThatRemovedItsNeighbourIsRecognisedByTheRestOfItsContent() {
        fun level(points: Int) =
            "    <level id=\"1\">\n        <prop n=\"SkillPoints\" v=\"$points\"/>\n        <prop n=\"Bonus\" v=\"b$points\"/>\n    </level>\n"
        val vanilla = "<skills>\n" + level(1) + level(2) + level(3) + "</skills>"
        val mod = "<skills>\n" + level(1) + level(3).replace("v=\"3\"", "v=\"30\"") + "</skills>"
        // 同一段里既删除又修改（2 个变 1 个）：整段采用 MOD 的内容，不走删除规则
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun siblingChangedDeepInsideIsToldApartFromANeighbourThatSharesAWholeChild() {
        fun level(talk: String, line: String, pause: String = "1") =
            "    <level id=\"1\">\n        <group n=\"Talk\">\n            <prop n=\"Say\" v=\"$talk\"/>\n        </group>\n" +
                "        <group n=\"Attracted\">\n            <prop n=\"Say\" v=\"$line\"/>\n            <prop n=\"Pause\" v=\"$pause\"/>\n        </group>\n    </level>\n"
        val vanilla = "<skills>\n" + level("a", "one") + level("b", "two") + level("b", "three") + "</skills>"
        val mod = "<skills>\n" + level("a", "one") + level("b", "three", "9") + "</skills>"
        // 同一段里既删除又修改：整段采用 MOD 的内容
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun siblingWhoseOnlyDistinctChildChangedIsToldApartByTheRestOfItsAttributes() {
        fun level(x: String, z: String = "9") =
            "    <level id=\"1\">\n        <prop n=\"Radius\" v=\"0.15\"/>\n        <prop n=\"Center\" x=\"$x\" y=\"5\" z=\"$z\"/>\n    </level>\n"
        val vanilla = "<skills>\n" + level("1") + level("2") + level("3") + "</skills>"
        val mod = "<skills>\n" + level("1") + level("3", "9.5") + "</skills>"
        // 同一段里既删除又修改：整段采用 MOD 的内容
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun siblingWhoseWholeContentChangedNextToARemovedOneIsAmbiguous() {
        // MOD 可能删除了第二个 level 并修改了第三个，也可能删除了第三个并修改了第二个
        val mod = vanilla.replace(level(2), "").replace("<prop n=\"SkillPoints\" v=\"3\"/>", "<prop n=\"SkillPoints\" v=\"30\"/>")
        // 有歧义的一段不去猜，整段采用 MOD 的内容
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun newRepeatedSiblingsAreAllAdded() {
        val twoNew = fasterSpeed.replace(
            "</skills>",
            "    <item id=\"x\">\n        <prop n=\"A\" v=\"1\"/>\n    </item>\n    <item id=\"x\">\n        <prop n=\"A\" v=\"2\"/>\n    </item>\n</skills>"
        )
        val merged = mergeChain(vanilla, listOf(twoNew))
        assertTrue("<prop n=\"A\" v=\"1\"/>" in merged, merged)
        assertTrue("<prop n=\"A\" v=\"2\"/>" in merged, merged)
        assertTrue(merged.indexOf("<prop n=\"A\" v=\"1\"/>") < merged.indexOf("<prop n=\"A\" v=\"2\"/>"), merged)
        assertTrue("<prop n=\"Speed\" v=\"2.0\"/>" in merged, merged)
    }

    private fun typed(type: String, prop: String, value: String) =
        "    <level id=\"1\" type=\"$type\">\n        <prop n=\"$prop\" v=\"$value\"/>\n    </level>\n"

    private val typedLevels = "<skills>\n" + typed("Fighter", "X", "1") + typed("Runner", "X", "2") + typed("Status", "X", "3") + "</skills>"

    @Test
    fun swappedSiblingsWithOtherAttributesAreNotMixed() {
        // 带子元素的元素合并时保留自身属性：互相覆盖的话，每个都会拿到对方的子元素
        val swapped = "<skills>\n" + typed("Runner", "X", "2") + typed("Fighter", "X", "1") + typed("Status", "X", "3") + "</skills>"
        assertEquals(typedLevels, mergeChain(typedLevels, listOf(swapped)))
    }

    @Test
    fun siblingRemovedAndAnotherAddedDoNotMixTheOnesBetweenThem() {
        // 与 default_levels.xml 一样：<level id="1"> 的数量相同，但不是同一批
        val vanilla = "<skills>\n" + typed("Status", "Penalty", "-60") + typed("Status", "Reward", "0.4") + typed("Runner", "Fitness", "1.5") +
            typed("Driver", "Points", "0") + "</skills>"
        val mod = vanilla.replace(typed("Status", "Penalty", "-60"), "").replace("</skills>", typed("Status", "New", "1") + "</skills>")
        assertTrue(mod.count("<level") == 4)
        val added = vanilla.replace("</skills>", typed("Status", "New", "1") + "</skills>")
        assertEquals(added.withoutWhitespace(), mergeChain(vanilla, listOf(mod)).withoutWhitespace())
        // 两种合并顺序下，另一个 MOD 的修改都落在同一个 level 上
        val fitter = vanilla.replace("v=\"1.5\"", "v=\"2.5\"")
        val expected = added.replace("v=\"1.5\"", "v=\"2.5\"").withoutWhitespace()
        assertEquals(expected, mergeChain(vanilla, listOf(mod, fitter)).withoutWhitespace())
        assertEquals(expected, mergeChain(vanilla, listOf(fitter, mod)).withoutWhitespace())
    }

    @Test
    fun insertAndChangeInTheSameRangeIsAsked() {
        fun level(a: Int, b: Int, c: Int, d: Int) = "    <level id=\"1\">\n        <prop n=\"A\" v=\"$a\"/>\n        <prop n=\"B\" v=\"$b\"/>\n" +
            "        <prop n=\"C\" v=\"$c\"/>\n        <prop n=\"D\" v=\"$d\"/>\n    </level>\n"
        fun skills(vararg levels: String) = "<skills>\n" + levels.joinToString("") + "</skills>"
        val first = level(1, 10, 100, 1000)
        val third = level(3, 30, 300, 3000)
        val vanilla = skills(first, level(2, 20, 200, 2000), third)
        // 一个 MOD 修改第二个 level 的一个值；另一个改了另外两个值，并添加了它原来内容的副本
        val one = skills(first, level(2, 20, 200, 2001), third)
        val other = skills(first, level(2, 21, 201, 2000), level(9, 20, 200, 2000), third)
        // 两个 MOD 都改了第二个 level 所在的这一段，且其中一个是 1 个变 2 个：整段询问用户，选哪边就是哪边的整段
        val firstResolver = TestResolver()
        assertEquals(other.withoutWhitespace(), mergeChain(vanilla, listOf(one, other), firstResolver).withoutWhitespace())
        assertEquals(1, firstResolver.asked.size)
        val secondResolver = TestResolver()
        assertEquals(one.withoutWhitespace(), mergeChain(vanilla, listOf(other, one), secondResolver).withoutWhitespace())
        assertEquals(1, secondResolver.asked.size)
    }

    @Test
    fun differentSiblingsAddedByTwoModsAreBothKept() {
        fun level(prop: String) = "    <level id=\"1\">\n        <prop n=\"$prop\" v=\"1\"/>\n    </level>\n"
        val resolver = TestResolver()
        val merged = mergeChain(
            vanilla, listOf(vanilla.replace(level(3), level(3) + level("Bonus")), vanilla.replace(level(3), level(3) + level("Extra"))), resolver
        )
        assertTrue("<prop n=\"Bonus\" v=\"1\"/>" in merged && "<prop n=\"Extra\" v=\"1\"/>" in merged, merged)
        assertEquals(5, merged.count("<level"), merged)
        assertEquals(0, resolver.asked.size)
    }

    @Test
    fun differentSiblingsAddedByTwoModsInTheSamePlaceAreBothKept() {
        // 两个 MOD 都新增了第四个 level：一个是 4 点，另一个是 5 点。内容不同就都保留，先合并的在前
        val resolver = TestResolver()
        val merged = mergeChain(
            vanilla, listOf(vanilla.replace(level(3), level(3) + level(4)), vanilla.replace(level(3), level(3) + level(5))), resolver
        )
        assertEquals(5, merged.count("<level"), merged)
        assertTrue(merged.indexOf("v=\"4\"/>") in 0 until merged.indexOf("v=\"5\"/>"), merged)
        assertEquals(0, resolver.asked.size)
    }

    @Test
    fun identicalSiblingsAddedByTwoModsAreNotDuplicated() {
        val added = vanilla.replace(level(3), level(3) + level(4))
        val merged = mergeChain(vanilla, listOf(added, added.replace("<prop n=\"Speed\" v=\"1.0\"/>", "<prop n=\"Speed\" v=\"2.0\"/>")))
        assertEquals(fasterSpeed.replace(level(3), level(3) + level(4)).withoutWhitespace(), merged.withoutWhitespace())
    }

    @Test
    fun differentSiblingsThatVanillaDoesNotHaveAreBothKept() {
        // 原版没有 <item id="x">：第一个 MOD 新增了两个，第二个 MOD 带了其中第一个和另一个新的
        val added = vanilla.replace("</skills>", item("1", "2", "3") + item("4", "5", "6") + "</skills>")
        val other = added.replace(item("4", "5", "6"), item("7", "8", "9"))
        val resolver = TestResolver()
        val merged = mergeChain(vanilla, listOf(added, other), resolver)
        for (value in listOf("1", "4", "7")) assertEquals(1, merged.count("<item id=\"x\" a=\"$value\""), merged)
        assertEquals(3, merged.count("<item"), merged)
        assertEquals(0, resolver.asked.size)
    }

    private fun item(a: String, b: String, c: String) = "    <item id=\"x\" a=\"$a\" b=\"$b\" c=\"$c\"/>\n"

    @Test
    fun siblingAddedByAModAndChangedByALaterOneIsKeptTwice() {
        // 原版没有 <item id="x">：第二个 MOD 带着第一个 MOD 新增的那些，但有差异。
        // 相同的只保留一个；不同的无法判断是不是同一个，按「两边新增不同内容都保留」处理
        val added = vanilla.replace("</skills>", item("1", "2", "3") + item("4", "5", "6") + "</skills>")
        val resolver = TestResolver()
        val merged = mergeChain(vanilla, listOf(added, added.replace("c=\"6\"", "c=\"7\"")), resolver)
        assertEquals(3, merged.count("<item"), merged)
        assertTrue("c=\"3\"" in merged && "c=\"6\"" in merged && "c=\"7\"" in merged, merged)
        assertEquals(0, resolver.asked.size)
    }

    @Test
    fun siblingWithFewAttributesAddedByAModAndChangedByALaterOneIsAsked() {
        val added = vanilla.replace("</skills>", "    <item id=\"x\" v=\"3\" w=\"1\"/>\n</skills>")
        val resolver = TestResolver()
        val merged = mergeChain(vanilla, listOf(added, added.replace("v=\"3\"", "v=\"4\"")), resolver)
        assertEquals(1, merged.count("<item"), merged)
        assertTrue("v=\"4\"" in merged, merged)
        assertEquals(1, resolver.asked.size)
    }

    @Test
    fun siblingWithItsAttributesInAnotherOrderIsNotDuplicated() {
        val added = vanilla.replace("</skills>", item("1", "2", "3") + item("4", "5", "6") + "</skills>")
        val reordered = added.replace(item("4", "5", "6"), "    <item b=\"5\" id=\"x\" c=\"6\" a=\"4\"/>\n")
        assertTrue(reordered != added)
        val resolver = TestResolver()
        assertEquals(added.withoutWhitespace(), mergeChain(vanilla, listOf(added, reordered), resolver).withoutWhitespace())
        assertEquals(0, resolver.asked.size)
    }

    @Test
    fun withoutVanillaTheDifferenceBetweenTwoVersionsIsAsked() {
        // 游戏中没有这个文件：两个 MOD 的重复兄弟元素直接互相配对
        val resolver = TestResolver()
        val context = newContext("scripts/skills/other.xml", "<other/>", resolver)
        val second = vanilla.replace("<prop n=\"SkillPoints\" v=\"2\"/>", "<prop n=\"SkillPoints\" v=\"20\"/>")
        val merged = merge(context, "mod1.pak", vanilla, "mod2.pak", second, false)
        assertEquals(second, merged)
        assertEquals(1, resolver.asked.size)
        assertEquals("<prop n=\"SkillPoints\" v=\"2\"/>", resolver.asked[0].baseNode.sourceText)
    }

    private val deleteXml = """{"scr": {"deletion": {"rules": [{"file": "scripts/skills/*.xml", "action": "DELETE"}]}}}"""

    @Test
    fun removedSiblingIsRestoredByDefault() {
        // 删除走删除规则：默认规则（RESTORE）补回被删除的 level
        val withoutSecond = vanilla.replace(level(2), "")
        assertEquals(vanilla, mergeChain(vanilla, listOf(withoutSecond)))
    }

    @Test
    fun removedSiblingIsDeletedByARule() {
        val withoutSecond = vanilla.replace(level(2), "")
        assertEquals(withoutSecond.withoutWhitespace(), mergeChain(vanilla, listOf(withoutSecond), rules = deleteXml).withoutWhitespace())
        // 已删除的不会被后面只带原版内容的 MOD 补回来，另一个 MOD 的修改照常合并
        val expected = withoutSecond.replace("<prop n=\"Speed\" v=\"1.0\"/>", "<prop n=\"Speed\" v=\"2.0\"/>")
        assertEquals(expected.withoutWhitespace(), mergeChain(vanilla, listOf(withoutSecond, fasterSpeed), rules = deleteXml).withoutWhitespace())
        assertEquals(expected.withoutWhitespace(), mergeChain(vanilla, listOf(fasterSpeed, withoutSecond), rules = deleteXml).withoutWhitespace())
    }

    @Test
    fun removedUniqueElementIsDeletedByARule() {
        // 非重复的元素同样走删除规则
        val withoutJump = vanilla.replace("    <prop n=\"Jump\" v=\"1.0\"/>\n", "")
        assertTrue(withoutJump != vanilla)
        assertEquals(vanilla, mergeChain(vanilla, listOf(withoutJump)))
        assertEquals(withoutJump.withoutWhitespace(), mergeChain(vanilla, listOf(withoutJump), rules = deleteXml).withoutWhitespace())
    }

    @Test
    fun removingAChangedSiblingIsAskedAsAModifyDeleteConflict() {
        val askXml = """{"scr": {"deletion": {"rules": [{"file": "scripts/skills/*.xml", "action": "ASK"}]}}}"""
        val secondChanged = vanilla.replace("<prop n=\"SkillPoints\" v=\"2\"/>", "<prop n=\"SkillPoints\" v=\"20\"/>")
        val withoutSecond = vanilla.replace(level(2), "")
        val resolver = TestResolver()
        val merged = mergeChain(vanilla, listOf(secondChanged, withoutSecond), resolver, askXml)
        // TestResolver 对删除选择 MOD，即删除
        assertEquals(withoutSecond.withoutWhitespace(), merged.withoutWhitespace())
    }

    @Test
    fun conflictShowsTheModThatLastChangedTheRepeatedSibling() {
        // 冲突提示中累积侧的 MOD 名是该节点当前内容的来源，重复的 level 之间互不影响
        val levels = "<skills>\n<level id=\"1\">\n    <prop n=\"P\" v=\"1\"/>\n</level>\n<level id=\"1\">\n    <prop n=\"P\" v=\"2\"/>\n</level>\n</skills>"
        val resolver = TestResolver()
        mergeChain(
            levels,
            listOf(levels.replace("v=\"1\"", "v=\"10\""), levels.replace("v=\"2\"", "v=\"20\""), levels.replace("v=\"2\"", "v=\"30\"")),
            resolver
        )
        assertEquals(listOf("mod2.pak"), resolver.asked.map { record: ConflictRecord -> record.baseModName })
    }
}
