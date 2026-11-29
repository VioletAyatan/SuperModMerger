package ankol.mod.merger.mergers.scr

import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseModManager
import ankol.mod.merger.core.FileMergerEngine
import ankol.mod.merger.core.files.InMemoryArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.DeletionRecord
import ankol.mod.merger.tools.Tools
import org.junit.After
import org.junit.Ignore
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 函数块头部参数（`Name(参数...) { ... }` 中括号里的参数）的三方合并测试。
 *
 * 函数块的签名只包含函数名和第一个参数，签名匹配后块头的其余参数需要单独比较：
 * 只有一方改了就采用改动，双方改成不同的值就询问用户；块内语句照常逐条合并。
 *
 * 文本夹具统一成 LF（源文件可能被 git 检出为 CRLF），CRLF 场景单独构造。
 *
 * 用例按真实文件的写法组织（困兽 / 消光2 原版 data0、data1 统计）：
 * - 约 32 万个函数块，84% 嵌套在其他块里，14% 没有参数，67% 有两个以上参数
 * - 约 60% 的块属于「同一父块下函数名和第一个参数都相同」的家族（如连续 49 个 `OR()`）
 * - 约 4900 个块头和 `{` 之间有注释，约 80 个块头跨行，少量参数里嵌套括号或引用常量
 * - 一个实际 MOD 合集改了 172 处块头，大多是 gpufx 发射器开关 `GpuFxEmitter("clouds", 0)` → `1`
 */
class ScrBlockHeaderMergeTest {
    private val relPath = "scripts/probe/block_header_test.scr"
    private val tempDirs = mutableListOf<Path>()
    private val managers = mutableListOf<BaseModManager>()

    /**
     * 记录需要用户选择的冲突，并按 [choose] 给出选择
     *
     * @param choose 对每个需要选择的冲突返回用户的选择，默认采用新 MOD
     */
    private class RecordingResolver(
        private val choose: (ConflictRecord) -> UserChoice = { _: ConflictRecord -> UserChoice.MERGE_MOD },
    ) : ConflictResolver {
        val asked = mutableListOf<ConflictRecord>()

        override fun resolveConflict(conflicts: MutableList<ConflictRecord>) {
            for (conflict in conflicts) {
                if (conflict.userChoice == null) {
                    asked += conflict.copy()
                    conflict.userChoice = choose(conflict)
                }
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
     * 模拟 [FileMergerEngine] 的顺序合并：原版 + mod1，然后依次合并后续 MOD。
     *
     * @param vanilla 原版文件内容；为 null 时原版包里没有这个文件，从 mod1 开始合并
     * @param mods 依次合并的 MOD 文件内容
     * @param resolver 冲突处理器
     * @return 合并结果
     */
    private fun mergeChain(vanilla: String?, mods: List<String>, resolver: ConflictResolver = RecordingResolver()): String {
        val sourceDir = Files.createTempDirectory("smm_block_header_test_")
        tempDirs.add(sourceDir)
        ZipOutputStream(Files.newOutputStream(sourceDir.resolve("data0.pak"))).use { zip: ZipOutputStream ->
            // 没有原版文件时放一个无关文件，保证 data0.pak 有效
            zip.putNextEntry(ZipEntry(if (vanilla != null) relPath else "scripts/probe/unrelated.scr"))
            zip.write((vanilla ?: "sub main()\n{\n}").toByteArray())
            zip.closeEntry()
        }
        val baseModManager = BaseModManager(sourceDir)
        managers.add(baseModManager)
        val context = MergeContext(baseModManager, resolver)

        var accumulated = vanilla ?: mods.first()
        var accumulatedName = if (vanilla != null) "data0.pak" else "mod1.pak"
        val firstIndex = if (vanilla != null) 0 else 1
        for (index in firstIndex until mods.size) {
            val modName = "mod${index + 1}.pak"
            context.configure(relPath, accumulatedName, modName, vanilla != null && index == 0)
            accumulated = TechlandScrFileMerger(context).merge(
                InMemoryArchiveFile("block_header_test.scr", relPath, mutableListOf(accumulatedName), accumulated),
                InMemoryArchiveFile("block_header_test.scr", relPath, mutableListOf(modName), mods[index]),
            ).mergedContent
            accumulatedName = modName
        }
        return accumulated
    }

    /**
     * 在 [text] 中把 [old] 替换为 [new]；[old] 必须恰好出现一次，避免替换落空让用例失去意义
     *
     * @param text 原文本
     * @param old 要替换的片段
     * @param new 替换成的片段
     * @return 替换后的文本
     */
    private fun edit(text: String, old: String, new: String): String {
        val count = text.split(old).size - 1
        assertEquals(1, count, "'$old' 应恰好出现一次，实际 $count 次")
        return text.replace(old, new)
    }

    /**
     * 特效文件：顶层就是函数块，块头第二个参数是发射器开关（困兽 ft_blood_burst_impale_01.gpufx 的真实改法）
     */
    private val gpuFx = """
        GpuFxEmitter("spray", 1)
        {
            SpawnProbability(1.000000);
            EmissionRange(0.000000, 10.000000);
        }
        GpuFxEmitter("clouds", 0)
        {
            SpawnProbability(1.000000);
            ZOffset(0.000000);
        }
        GpuFxMeshFx("Light dynCONT NIGHT", 0)
        {
            Technique("opq");
        }
    """.trimIndent().replace("\r\n", "\n")

    /**
     * 战利品文件：同名块按第一个参数区分，难度写在块头里（issue #38 的 containers.loot）
     */
    private val loot = """
        sub main()
        {
            MeshLootType("furniture_chest.msh", "ornated_oriental", "WeaponChestHard", "Hard", false)
            {
                SetSlotLootType("hook_loot_01", "ValuablesChestHard", 0.0);
            }
            MeshLootType("furniture_locker.msh", "ornated_golden", "ValuablesChestHard", "Medium", false)
            {
                SetSlotLootType("hook_loot_01", "ValuablesChestHard", 1.0);
            }
            MeshLootType("locker.msh", "default", "Locker", "", false);
        }
    """.trimIndent().replace("\r\n", "\n")

    /**
     * 两层嵌套的块，父块和子块都有可改的块头参数
     */
    private val nested = """
        sub main()
        {
            Group("g", 1)
            {
                Item("a", 1)
                {
                    Value(1);
                }
            }
        }
    """.trimIndent().replace("\r\n", "\n")

    /**
     * 同名、第一个参数也相同的一组块（按出现顺序区分）
     */
    private val family = """
        sub main()
        {
            Item("weapon", "knife", 1)
            {
                Value(1);
            }
            Item("weapon", "axe", 1)
            {
                Value(2);
            }
            Item("weapon", "bat", 1)
            {
                Value(3);
            }
        }
    """.trimIndent().replace("\r\n", "\n")

    // ---------------------------------------------------------------- 单个 MOD

    /**
     * 只合并一个 MOD（原版 + mod1），块头改动就要保留
     */
    @Test
    fun singleModHeaderChangeIsKept() {
        val mod = edit(gpuFx, "GpuFxEmitter(\"clouds\", 0)", "GpuFxEmitter(\"clouds\", 1)")
        val merged = mergeChain(gpuFx, listOf(mod))
        assertEquals(mod, merged)
    }

    /**
     * 同一个 MOD 同时改了块头和块内语句，两处都保留
     */
    @Test
    fun headerAndBodyChangedBySameModAreBothKept() {
        val mod = edit(
            edit(loot, "\"Hard\", false)", "\"\", false)"),
            "\"ValuablesChestHard\", 0.0);",
            "\"ValuablesChestHard\", 0.5);"
        )
        assertEquals(mod, mergeChain(loot, listOf(mod)))
    }

    /**
     * 一个 MOD 批量改了文件里所有块的块头，另一个 MOD 改了所有块内语句
     */
    @Test
    fun everyHeaderChangedByOneModAndEveryBodyByAnother() {
        val vanilla = buildString {
            append("sub main()\n{\n")
            for (i in 0 until 50) {
                append("    MeshLootType(\"mesh_$i.msh\", \"skin_$i\", \"Loot_$i\", \"Hard\", false)\n")
                append("    {\n        SetSlotLootType(\"hook_$i\", \"Loot_$i\", 0.0);\n    }\n")
            }
            append("}")
        }
        val noLock = vanilla.replace("\"Hard\", false)", "\"\", false)")
        val moreLoot = vanilla.replace(", 0.0);", ", 0.5);")
        val expected = noLock.replace(", 0.0);", ", 0.5);")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(vanilla, listOf(noLock, moreLoot), resolver))
        assertEquals(0, resolver.asked.size)
    }

    // ---------------------------------------------------------------- 多个 MOD

    /**
     * issue #38 的最小复现：mod1 改块头，mod2 改块外的调用，两处都保留
     */
    @Test
    fun headerChangeAndAnotherModsCallChangeAreBothKept() {
        val vanilla = """
            sub Main()
            {
                Box("a", "hard")
                {
                    Slot("s1", 1.0);
                }
                Call("x", 1);
            }
        """.trimIndent().replace("\r\n", "\n")
        val modA = edit(vanilla, "Box(\"a\", \"hard\")", "Box(\"a\", \"\")")
        val modB = edit(vanilla, "Call(\"x\", 1);", "Call(\"x\", 2);")
        val expected = edit(modA, "Call(\"x\", 1);", "Call(\"x\", 2);")
        assertEquals(expected, mergeChain(vanilla, listOf(modA, modB)))
    }

    /**
     * 先合并的 MOD 改块头，后合并的 MOD 改块内语句，两处都保留且不询问
     */
    @Test
    fun headerChangeFromFirstModIsKept() {
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val moreLoot = edit(loot, "\"ValuablesChestHard\", 0.0);", "\"ValuablesChestHard\", 0.5);")
        val expected = edit(noLock, "\"ValuablesChestHard\", 0.0);", "\"ValuablesChestHard\", 0.5);")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(loot, listOf(noLock, moreLoot), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 顺序反过来：后合并的 MOD 改块头，同样保留且不询问
     */
    @Test
    fun headerChangeFromLaterModIsKept() {
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val moreLoot = edit(loot, "\"ValuablesChestHard\", 0.0);", "\"ValuablesChestHard\", 0.5);")
        val expected = edit(noLock, "\"ValuablesChestHard\", 0.0);", "\"ValuablesChestHard\", 0.5);")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(loot, listOf(moreLoot, noLock), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 两个 MOD 改了不同块的块头，都保留且不询问
     */
    @Test
    fun differentBlocksHeadersChangedByTwoModsAreBothKept() {
        val modA = edit(gpuFx, "GpuFxEmitter(\"clouds\", 0)", "GpuFxEmitter(\"clouds\", 1)")
        val modB = edit(gpuFx, "GpuFxMeshFx(\"Light dynCONT NIGHT\", 0)", "GpuFxMeshFx(\"Light dynCONT NIGHT\", 1)")
        val expected = edit(modA, "GpuFxMeshFx(\"Light dynCONT NIGHT\", 0)", "GpuFxMeshFx(\"Light dynCONT NIGHT\", 1)")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(gpuFx, listOf(modA, modB), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 两个 MOD 改成相同的值，不询问
     */
    @Test
    fun identicalHeaderChangesAreNotAsked() {
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val resolver = RecordingResolver()
        assertEquals(noLock, mergeChain(loot, listOf(noLock, noLock), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 后合并的 MOD 块头与原版一致（它没改这里），保留前一个 MOD 的块头改动
     */
    @Test
    fun laterModWithVanillaHeaderKeepsTheEarlierChange() {
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val moreLoot = edit(loot, "\"ValuablesChestHard\", 1.0);", "\"ValuablesChestHard\", 2.0);")
        val expected = edit(noLock, "\"ValuablesChestHard\", 1.0);", "\"ValuablesChestHard\", 2.0);")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(loot, listOf(noLock, moreLoot), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 三个 MOD：mod1 改块头，mod2 带着原版的这个文件，mod3 改块内语句
     */
    @Test
    fun headerChangeSurvivesAnUntouchedModInBetween() {
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val moreLoot = edit(loot, "\"ValuablesChestHard\", 0.0);", "\"ValuablesChestHard\", 0.5);")
        val expected = edit(noLock, "\"ValuablesChestHard\", 0.0);", "\"ValuablesChestHard\", 0.5);")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(loot, listOf(noLock, loot, moreLoot), resolver))
        assertEquals(0, resolver.asked.size)
    }

    // ---------------------------------------------------------------- 冲突

    /**
     * 两个 MOD 把同一个块头改成不同的值：只就块头询问一次，询问内容只有块头，块内语句不受影响
     */
    @Test
    fun conflictingHeadersAskAboutTheHeaderOnly() {
        val easy = edit(loot, "\"Hard\", false)", "\"Easy\", false)")
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val resolver = RecordingResolver()
        val merged = mergeChain(loot, listOf(easy, noLock), resolver)

        assertEquals(1, resolver.asked.size)
        assertEquals(
            "MeshLootType(\"furniture_chest.msh\", \"ornated_oriental\", \"WeaponChestHard\", \"Easy\", false)",
            resolver.asked[0].baseNode.sourceText
        )
        assertEquals(
            "MeshLootType(\"furniture_chest.msh\", \"ornated_oriental\", \"WeaponChestHard\", \"\", false)",
            resolver.asked[0].modNode.sourceText
        )
        assertEquals(noLock, merged)
    }

    /**
     * 同一个块头里两个 MOD 各改了不同的参数：块头作为整体比较，询问一次
     */
    @Test
    fun differentArgumentsOfTheSameHeaderAreAskedOnce() {
        val easy = edit(loot, "\"Hard\", false)", "\"Easy\", false)")
        val reskin = edit(loot, "\"ornated_oriental\"", "\"plain\"")
        val resolver = RecordingResolver()
        assertEquals(reskin, mergeChain(loot, listOf(easy, reskin), resolver))
        assertEquals(1, resolver.asked.size)
    }

    /**
     * 块头冲突时用户选择保留之前的版本：块头不变，新 MOD 对块内语句的改动照常合并
     */
    @Test
    fun keepingTheEarlierHeaderStillMergesTheBody() {
        val easy = edit(loot, "\"Hard\", false)", "\"Easy\", false)")
        val noLockMoreLoot = edit(
            edit(loot, "\"Hard\", false)", "\"\", false)"),
            "\"ValuablesChestHard\", 0.0);",
            "\"ValuablesChestHard\", 0.5);"
        )
        val expected = edit(easy, "\"ValuablesChestHard\", 0.0);", "\"ValuablesChestHard\", 0.5);")
        val resolver = RecordingResolver { _: ConflictRecord -> UserChoice.BASE_MOD }
        assertEquals(expected, mergeChain(loot, listOf(easy, noLockMoreLoot), resolver))
        assertEquals(1, resolver.asked.size)
    }

    /**
     * 冲突提示里「之前的 MOD」是最后改过这个块头的 MOD，而不是紧挨着的上一个 MOD
     */
    @Test
    fun conflictNamesTheModThatChangedTheHeader() {
        val easy = edit(loot, "\"Hard\", false)", "\"Easy\", false)")
        val moreLoot = edit(loot, "\"ValuablesChestHard\", 1.0);", "\"ValuablesChestHard\", 2.0);")
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val resolver = RecordingResolver()
        mergeChain(loot, listOf(easy, moreLoot, noLock), resolver)
        assertEquals(listOf("mod1.pak"), resolver.asked.map { record: ConflictRecord -> record.baseModName })
    }

    // ---------------------------------------------------------------- 写法

    /**
     * 只改了块头里的空格、换行，参数没变：不算改动，保留之前的文本，不询问
     */
    @Test
    fun whitespaceOnlyHeaderChangeIsIgnored() {
        val reformatted = edit(
            loot,
            "MeshLootType(\"furniture_chest.msh\", \"ornated_oriental\", \"WeaponChestHard\", \"Hard\", false)",
            "MeshLootType( \"furniture_chest.msh\",\"ornated_oriental\",\n        \"WeaponChestHard\",\"Hard\",false )"
        )
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val resolver = RecordingResolver()
        assertEquals(noLock, mergeChain(loot, listOf(noLock, reformatted), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 跨行书写的块头（原版约 80 处），改其中一个参数
     */
    @Test
    fun multiLineHeaderChangeIsKept() {
        val vanilla = """
            sub main()
            {
                Layer("main",
                      "left",
                      "right",
                      1.0)
                {
                    Value(1);
                }
            }
        """.trimIndent().replace("\r\n", "\n")
        val mod = edit(vanilla, "1.0)", "2.5)")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    /**
     * 块头和 `{` 之间有注释（原版约 4900 处）：只替换块头，注释保留
     */
    @Test
    fun commentBetweenHeaderAndBraceIsKept() {
        val vanilla = """
            sub main()
            {
                Preset("FT_Showcase", 1) // showcase preset
                {
                    Value(1);
                }
            }
        """.trimIndent().replace("\r\n", "\n")
        val mod = edit(vanilla, "Preset(\"FT_Showcase\", 1)", "Preset(\"FT_Showcase\", 2)")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    /**
     * 参数里有常量名、带逗号和括号的字符串，同时改了其中两个参数
     */
    @Test
    fun headerWithConstantsAndTrickyStringsIsCompared() {
        val vanilla = """
            sub main()
            {
                EnemyTypeProgress(EnemyType_Vessel, "Tier, (A)", Difficulty_Hard)
                {
                    Value(1);
                }
            }
        """.trimIndent().replace("\r\n", "\n")
        val mod = edit(
            vanilla,
            "\"Tier, (A)\", Difficulty_Hard)",
            "\"Tier, (B)\", Difficulty_Easy)"
        )
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    /**
     * MOD 在块头末尾加了一个参数（参数个数变化，函数名和第一个参数不变）
     */
    @Test
    fun argumentAddedToHeaderIsKept() {
        val mod = edit(gpuFx, "GpuFxEmitter(\"clouds\", 0)", "GpuFxEmitter(\"clouds\", 0, 1)")
        assertEquals(mod, mergeChain(gpuFx, listOf(mod)))
    }

    /**
     * MOD 删掉了块头的一个参数
     */
    @Test
    fun argumentRemovedFromHeaderIsKept() {
        val mod = edit(loot, "\"WeaponChestHard\", \"Hard\", false)", "\"WeaponChestHard\", \"Hard\")")
        assertEquals(mod, mergeChain(loot, listOf(mod)))
    }

    /**
     * 没有参数的块（原版约 14%）：块头没东西可比，块内改动照常合并
     */
    @Test
    fun blockWithoutArgumentsStillMergesItsBody() {
        val vanilla = """
            sub main()
            {
                Stamina_Lvl_1()
                {
                    Param("MaxStamina", "100");
                }
            }
        """.trimIndent().replace("\r\n", "\n")
        val mod = edit(vanilla, "\"100\"", "\"150\"")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    /**
     * Windows 换行（CRLF）的文件，块头替换后换行保持不变
     */
    @Test
    fun crlfFileKeepsItsLineEndings() {
        val vanilla = gpuFx.replace("\n", "\r\n")
        val mod = edit(vanilla, "GpuFxEmitter(\"clouds\", 0)", "GpuFxEmitter(\"clouds\", 1)")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    // ---------------------------------------------------------------- 嵌套

    /**
     * 嵌套在其他块里的函数块（原版 84% 的块都是嵌套的）
     */
    @Test
    fun nestedBlockHeaderChangeIsKept() {
        val mod = edit(nested, "Item(\"a\", 1)", "Item(\"a\", 2)")
        assertEquals(mod, mergeChain(nested, listOf(mod)))
    }

    /**
     * 父块和子块的块头被同一个 MOD 同时改了
     */
    @Test
    fun parentAndChildHeadersChangedTogetherAreBothKept() {
        val mod = edit(edit(nested, "Group(\"g\", 1)", "Group(\"g\", 2)"), "Item(\"a\", 1)", "Item(\"a\", 2)")
        assertEquals(mod, mergeChain(nested, listOf(mod)))
    }

    /**
     * 父块的块头被 mod1 改，子块的块头被 mod2 改，两处都保留
     */
    @Test
    fun parentAndChildHeadersChangedByDifferentModsAreBothKept() {
        val modA = edit(nested, "Group(\"g\", 1)", "Group(\"g\", 2)")
        val modB = edit(nested, "Item(\"a\", 1)", "Item(\"a\", 2)")
        val expected = edit(modA, "Item(\"a\", 1)", "Item(\"a\", 2)")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(nested, listOf(modA, modB), resolver))
        assertEquals(0, resolver.asked.size)
    }

    // ---------------------------------------------------------------- 同名同首参的块

    /**
     * 同名同首参的一组块（原版约 60% 的块属于这种家族），数量不变时改中间那个的块头
     */
    @Test
    fun headerChangeInARepeatedFamilyIsKept() {
        val mod = edit(family, "Item(\"weapon\", \"axe\", 1)", "Item(\"weapon\", \"axe\", 5)")
        assertEquals(mod, mergeChain(family, listOf(mod)))
    }

    /**
     * 同一家族里，两个 MOD 改了不同成员的块头，都保留且不询问
     */
    @Test
    fun twoModsChangingDifferentMembersOfAFamilyAreBothKept() {
        val modA = edit(family, "Item(\"weapon\", \"knife\", 1)", "Item(\"weapon\", \"knife\", 4)")
        val modB = edit(family, "Item(\"weapon\", \"bat\", 1)", "Item(\"weapon\", \"bat\", 6)")
        val expected = edit(modA, "Item(\"weapon\", \"bat\", 1)", "Item(\"weapon\", \"bat\", 6)")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(family, listOf(modA, modB), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 同一家族里，MOD 在末尾追加了一个新块，同时改了已有块的块头
     */
    @Test
    fun headerChangeInAFamilyWithABlockAppendedAtTheEnd() {
        val mod = edit(
            edit(family, "Item(\"weapon\", \"knife\", 1)", "Item(\"weapon\", \"knife\", 4)"),
            "        Value(3);\n    }\n",
            "        Value(3);\n    }\n    Item(\"weapon\", \"spear\", 1)\n    {\n        Value(4);\n    }\n"
        )
        val merged = mergeChain(family, listOf(mod))
        assertTrue("Item(\"weapon\", \"knife\", 4)" in merged, merged)
        assertTrue("Item(\"weapon\", \"spear\", 1)" in merged, merged)
        assertEquals(1, merged.split("Item(\"weapon\", \"knife\"").size - 1, merged)
    }

    /**
     * 同一家族里，mod1 在中间插入一个新块，mod2 改了插入点之后那个块的块头。
     *
     * 这类块目前按出现顺序配对，中间插入会让后面的块错位，要按内容配对（PR #39 的 RepeatedSiblingAligner）后才能通过。
     * 只比较去掉空白后的结果：新增块的插入缩进由插入逻辑决定，不属于块头比较。
     */
    @Ignore("同首参家族中间插入后按顺序配对会错位，待按内容配对后启用")
    @Test
    fun headerChangeAfterABlockInsertedInTheMiddleOfAFamily() {
        val insert = edit(
            family,
            "        Value(1);\n    }\n",
            "        Value(1);\n    }\n    Item(\"weapon\", \"spear\", 1)\n    {\n        Value(4);\n    }\n"
        )
        val axe = edit(family, "Item(\"weapon\", \"axe\", 1)", "Item(\"weapon\", \"axe\", 5)")
        val expected = edit(insert, "Item(\"weapon\", \"axe\", 1)", "Item(\"weapon\", \"axe\", 5)")
        val resolver = RecordingResolver()
        val merged = mergeChain(family, listOf(insert, axe), resolver)
        assertEquals(withoutWhitespace(expected), withoutWhitespace(merged), merged)
        assertEquals(0, resolver.asked.size)
    }

    // ---------------------------------------------------------------- 原版没有的块 / 文件

    /**
     * mod1 新增了一个原版没有的块，mod2（如兼容补丁）带着它并改了块头：原版无从参考，询问。
     *
     * 只比较去掉空白后的结果：新增块的插入缩进由插入逻辑决定，不属于块头比较。
     */
    @Test
    fun headerOfABlockAddedByAModIsAskedWhenALaterModChangesIt() {
        val added = edit(
            gpuFx,
            "GpuFxMeshFx(\"Light dynCONT NIGHT\", 0)",
            "GpuFxEmitter(\"sparks\", 0)\n{\n    SpawnProbability(1.000000);\n}\nGpuFxMeshFx(\"Light dynCONT NIGHT\", 0)"
        )
        val patched = edit(added, "GpuFxEmitter(\"sparks\", 0)", "GpuFxEmitter(\"sparks\", 1)")
        val resolver = RecordingResolver()
        val merged = mergeChain(gpuFx, listOf(added, patched), resolver)
        assertEquals(withoutWhitespace(patched), withoutWhitespace(merged), merged)
        assertEquals(1, resolver.asked.size)
        assertEquals("GpuFxEmitter(\"sparks\", 0)", resolver.asked[0].baseNode.sourceText)
    }

    /**
     * 去掉所有空白字符，用于只关心内容、不关心排版的断言
     *
     * @param text 原文本
     * @return 去掉空白后的文本
     */
    private fun withoutWhitespace(text: String): String {
        return text.filterNot { char: Char -> char.isWhitespace() }
    }

    /**
     * 原版包里没有这个文件，两个 MOD 的块头不同：无从判断谁改的，询问
     */
    @Test
    fun withoutVanillaDifferentHeadersAreAsked() {
        val modB = edit(gpuFx, "GpuFxEmitter(\"clouds\", 0)", "GpuFxEmitter(\"clouds\", 1)")
        val resolver = RecordingResolver()
        assertEquals(modB, mergeChain(null, listOf(gpuFx, modB), resolver))
        assertEquals(1, resolver.asked.size)
        assertEquals("GpuFxEmitter(\"clouds\", 0)", resolver.asked[0].baseNode.sourceText)
    }

    /**
     * 原版包里没有这个文件，两个 MOD 完全相同：结果不变，不询问
     */
    @Test
    fun withoutVanillaIdenticalFilesChangeNothing() {
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val resolver = RecordingResolver()
        assertEquals(noLock, mergeChain(null, listOf(noLock, noLock), resolver))
        assertEquals(0, resolver.asked.size)
    }

    // ---------------------------------------------------------------- 不该动的情况

    /**
     * 后一个 MOD 的块头是原版写法（之前的 MOD 改过）：视为它没改，保留之前的改动
     */
    @Test
    fun laterModWithVanillaFileDoesNotUndoTheEarlierChange() {
        val noLock = edit(loot, "\"Hard\", false)", "\"\", false)")
        val resolver = RecordingResolver()
        assertEquals(noLock, mergeChain(loot, listOf(noLock, loot), resolver))
        assertEquals(0, resolver.asked.size)
    }

    /**
     * 普通函数调用 `Name(...);` 的参数比较不受影响（块头比较只针对带 `{ }` 的函数块）
     */
    @Test
    fun plainCallNextToABlockIsMergedAsBefore() {
        val modA = edit(loot, "\"Locker\", \"\", false);", "\"Locker\", \"\", true);")
        val modB = edit(loot, "\"Hard\", false)", "\"\", false)")
        val expected = edit(modA, "\"Hard\", false)", "\"\", false)")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(loot, listOf(modA, modB), resolver))
        assertEquals(0, resolver.asked.size)
    }
}
