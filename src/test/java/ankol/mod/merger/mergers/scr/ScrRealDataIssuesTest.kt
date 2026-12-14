package ankol.mod.merger.mergers.scr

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
 * 用真实游戏数据合并时发现的 SCR 问题。夹具按真实文件的写法手写，不含游戏文件：
 * - `inventory.scr`：MOD 改了物品块头里的类别，同时换了块内的 use；
 * - `frame_script_game.scr`：同名变量重复声明的一组语句里，MOD 删掉了其中两行；
 * - `lootpools_ft.loot`：同一个块里有两条一模一样的 use；
 * - 方法引用、宏的重复调用，字符串里的空白。
 */
class ScrRealDataIssuesTest {
    private val relPath = "scripts/probe/real_data_test.scr"
    private val tempDirs = mutableListOf<Path>()
    private val managers = mutableListOf<BaseModManager>()

    /**
     * 记录需要用户选择的冲突，一律采用新 MOD；删除询问一律保留
     */
    private class RecordingResolver : ConflictResolver {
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
     * 与 FileMergerEngine 相同的顺序：先原版 + mod1，再依次合并后续 MOD
     *
     * @param vanilla 原版文件内容
     * @param mods 依次合并的 MOD 文件内容
     * @param resolver 冲突处理器
     * @return 合并结果
     */
    private fun mergeChain(vanilla: String, mods: List<String>, resolver: ConflictResolver = RecordingResolver()): String {
        val sourceDir = Files.createTempDirectory("smm_scr_real_data_test_")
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
            accumulated = TechlandScrFileMerger(context).merge(
                InMemoryArchiveFile("real_data_test.scr", relPath, mutableListOf(accumulatedName), accumulated),
                InMemoryArchiveFile("real_data_test.scr", relPath, mutableListOf(modName), mod),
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

    // ---------------------------------------------------------------- inventory.scr

    private val inventory = """
        sub main()
        {
            Item("Bundle_Medicine", CategoryType_ItemBundle)
            {
                ItemType(ItemType_Bundle);
                use PickupSounds_Default();
                BundleItems()
                {
                    BundleItem("Medkit", 2);
                }
            }
            Item("Bundle_Knives", CategoryType_ItemBundle)
            {
                ItemType(ItemType_Bundle);
                use PickupSounds_Default();
            }
        }
    """.trimIndent()

    @Test
    fun itemCategoryChangedInTheHeaderIsKept() {
        val lootPack = edit(inventory, "Item(\"Bundle_Medicine\", CategoryType_ItemBundle)", "Item(\"Bundle_Medicine\", CategoryType_LootPack)")
        assertEquals(lootPack, mergeChain(inventory, listOf(lootPack)))
    }

    @Test
    fun useWithChangedArgumentsReplacesTheOldOne() {
        val vanilla = "sub main()\n{\n    LootedObject()\n    {\n        use Money_Low(weight = 1.0);\n    }\n}"
        val mod = edit(vanilla, "weight = 1.0", "weight = 3.0")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun itemHeaderAndBodyChangedByOneModAndAnotherItemByAnotherModAreAllKept() {
        val lootPack = edit(
            edit(inventory, "Item(\"Bundle_Medicine\", CategoryType_ItemBundle)", "Item(\"Bundle_Medicine\", CategoryType_LootPack)"),
            "        ItemType(ItemType_Bundle);\n        use PickupSounds_Default();\n        BundleItems",
            "        ItemType(ItemType_LootPack);\n        use PickupSounds_Default();\n        BundleItems"
        )
        val knives = edit(inventory, "Item(\"Bundle_Knives\", CategoryType_ItemBundle)", "Item(\"Bundle_Knives\", CategoryType_LootPack)")
        val expected = edit(lootPack, "Item(\"Bundle_Knives\", CategoryType_ItemBundle)", "Item(\"Bundle_Knives\", CategoryType_LootPack)")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(inventory, listOf(lootPack, knives), resolver))
        assertTrue(resolver.asked.isEmpty())
    }

    // ---------------------------------------------------------------- frame_script_game.scr

    private val frameScript = """
        sub main()
        {
            float blur = max(f_pp_blur, exhausted);
            float blur = max(f_pp_blur, starving);
            float blur = max(blur, tahir_fight);
            float blur = max(blur, poisoned);
            float blur = max(blur, decision * 0.2);
            float blur_on = blur * 2.0;
        }
    """.trimIndent()

    @Test
    fun lineRemovedFromRepeatedDeclarationsIsRestoredInPlace() {
        val removed = edit(frameScript, "    float blur = max(f_pp_blur, starving);\n", "")
        val merged = mergeChain(frameScript, listOf(removed))
        // 默认删除规则为补回：结果与原版相同，其余行不错位、不重复
        assertEquals(frameScript, merged)
    }

    @Test
    fun lineRemovedFromRepeatedDeclarationsAfterAnotherModsChange() {
        val changed = edit(frameScript, "max(blur, decision * 0.2)", "max(blur, decision * 0.3)")
        val removed = edit(frameScript, "    float blur = max(f_pp_blur, starving);\n", "")
        val merged = mergeChain(frameScript, listOf(changed, removed))
        assertEquals(changed, merged)
        assertEquals(1, merged.count("decision"), merged)
    }

    @Test
    fun repeatedDeclarationChangedByTwoModsAreBothKept() {
        val first = edit(frameScript, "max(blur, tahir_fight)", "max(blur, tahir_fight * 0.5)")
        val second = edit(frameScript, "max(blur, poisoned)", "max(blur, poisoned * 0.5)")
        val expected = edit(first, "max(blur, poisoned)", "max(blur, poisoned * 0.5)")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(frameScript, listOf(first, second), resolver))
        assertTrue(resolver.asked.isEmpty())
    }

    // ---------------------------------------------------------------- lootpools_ft.loot

    private val lootPool = """
        sub main()
        {
            LootedObject("Chest_Small")
            {
                use Money_Low(weight = 1.0);
                PermaWorld();
                use Money_Low(weight = 1.0);
            }
        }
    """.trimIndent()

    @Test
    fun identicalUseLinesAreBothKept() {
        val merged = mergeChain(lootPool, listOf(lootPool))
        assertEquals(lootPool, merged)
    }

    @Test
    fun changeToTheFirstOfTwoIdenticalUseLinesIsMerged() {
        val mod = edit(lootPool, "use Money_Low(weight = 1.0);\n        PermaWorld();", "use Money_Low(weight = 2.0);\n        PermaWorld();")
        assertEquals(mod, mergeChain(lootPool, listOf(mod)))
    }

    @Test
    fun changesToBothIdenticalUseLinesByTwoModsAreKept() {
        val first = edit(lootPool, "use Money_Low(weight = 1.0);\n        PermaWorld();", "use Money_Low(weight = 2.0);\n        PermaWorld();")
        val second = edit(lootPool, "PermaWorld();\n        use Money_Low(weight = 1.0);", "PermaWorld();\n        use Money_Low(weight = 5.0);")
        val expected = edit(first, "PermaWorld();\n        use Money_Low(weight = 1.0);", "PermaWorld();\n        use Money_Low(weight = 5.0);")
        val resolver = RecordingResolver()
        assertEquals(expected, mergeChain(lootPool, listOf(first, second), resolver))
        assertTrue(resolver.asked.isEmpty())
    }

    // ---------------------------------------------------------------- 重复调用与字符串

    @Test
    fun changeToTheFirstOfRepeatedMethodReferenceCallsIsMerged() {
        val vanilla = "sub main()\n{\n    Obj::Set(1);\n    Obj::Set(2);\n}"
        val mod = edit(vanilla, "Obj::Set(1);", "Obj::Set(10);")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun changeToTheFirstOfRepeatedMacroCallsIsMerged() {
        val vanilla = "sub main()\n{\n    \$M(1);\n    \$M(2);\n}"
        val mod = edit(vanilla, "\$M(1);", "\$M(10);")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun callsWithMixedArgumentCountsKeepEveryChange() {
        val vanilla = "sub main()\n{\n    F(1, a);\n    F();\n    F(2);\n}"
        val mod = edit(vanilla, "F(1, a);", "F(1, b);")
        val merged = mergeChain(vanilla, listOf(mod))
        assertEquals(mod, merged)
    }

    @Test
    fun whitespaceInsideAStringIsAChange() {
        val vanilla = "sub main()\n{\n    \$Text(\"a b\");\n}"
        val mod = edit(vanilla, "\"a b\"", "\"ab\"")
        assertEquals(mod, mergeChain(vanilla, listOf(mod)))
    }

    @Test
    fun whitespaceOutsideStringsIsNotAChange() {
        val vanilla = "sub main()\n{\n    \$Text(\"a b\", 1);\n}"
        val reformatted = edit(vanilla, "\$Text(\"a b\", 1);", "\$Text( \"a b\",1 );")
        val change = edit(vanilla, ", 1);", ", 2);")
        val resolver = RecordingResolver()
        assertEquals(change, mergeChain(vanilla, listOf(change, reformatted), resolver))
        assertTrue(resolver.asked.isEmpty())
    }

    // ---------------------------------------------------------------- 新增行的格式

    @Test
    fun lineAddedAfterASiblingUsesItsIndentAndTheFilesLineBreaks() {
        val vanilla = "!changeskin(s)\r\n!changeskin(s,i)\r\nsub main()\r\n{\r\n\tA(1);\r\n}\r\n"
        val first = edit(vanilla, "!changeskin(s,i)\r\n", "!changeskin(s,i)\r\n!changeskin(s,i,i)\r\n")
        val second = edit(vanilla, "\tA(1);\r\n", "\tA(1);\r\n\tB(2);\r\n")
        val expected = edit(first, "\tA(1);\r\n", "\tA(1);\r\n\tB(2);\r\n")
        assertEquals(expected, mergeChain(vanilla, listOf(first, second)))
    }
}
