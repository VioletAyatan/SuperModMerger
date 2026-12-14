package ankol.mod.merger

import ankol.mod.merger.antlr.scr.TechlandScriptLexer
import ankol.mod.merger.antlr.scr.TechlandScriptParser
import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.constants.ScrNodeType
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseModManager
import ankol.mod.merger.core.files.BaseFile
import ankol.mod.merger.core.files.InMemoryArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.DeletionRecord
import ankol.mod.merger.mergers.MergerFactory
import ankol.mod.merger.mergers.scr.TechlandScrFileVisitor
import ankol.mod.merger.mergers.scr.node.ScrContainerNode
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.Token
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Path
import kotlin.test.assertTrue

/**
 * 用真实游戏数据做合并回归，需要手动指定参数才会运行，否则跳过。
 *
 * 参数（`-D` 系统属性）：
 * - `probe.game`：原版 pak 所在目录（必填，也可以用环境变量 `PROBE_GAME`）；
 * - `probe.out`：结果输出目录（必填），结果写入 `results.jsonl`，不符合期望的样本写在同一目录下；
 * - `probe.mods`：解压后的 MOD 目录，每个子目录是一个 MOD，结构与 pak 内相同（不填则跳过 mods 阶段）；
 * - `probe.phases`：要运行的阶段，逗号分隔，默认 `identity,mods,synthetic`；
 * - `probe.baseline`：另一次运行的 `results.jsonl`，填写后会列出从「对」变成「错」的用例，有的话测试失败。
 *
 * 阶段：
 * - identity：每个可合并文件与自身合并，期望结果与原文完全相同；
 * - mods：原版 + 单个真实 MOD，期望结果与 MOD 原文一致（忽略空白）；
 * - synthetic：从原版 SCR 中挑出重复的函数块家族，构造两个 MOD 分别修改的场景，期望两边的修改都生效。
 */
class RealDataRegressionTest {
    /**
     * 所有冲突都选择当前 MOD，并统计被询问的次数
     */
    private class AcceptModResolver : ConflictResolver {
        var asked = 0

        override fun resolveConflict(conflicts: MutableList<ConflictRecord>) {
            asked += conflicts.count { record: ConflictRecord -> record.userChoice == null }
            for (record in conflicts) {
                record.userChoice = UserChoice.MERGE_MOD
            }
        }

        override fun resolveDeletionConflicts(deletions: MutableList<DeletionRecord>) {
            asked += deletions.size
            for (record in deletions) {
                record.userChoice = UserChoice.MERGE_MOD
            }
        }
    }

    /**
     * 一个合成场景
     *
     * @param name 场景名
     * @param mods 依次合并的 MOD 内容
     * @param expected 期望的合并结果
     */
    private class Case(val name: String, val mods: List<String>, val expected: String)

    /**
     * 对文本 [start, end) 的一次替换
     */
    private class Edit(val start: Int, val end: Int, val text: String)

    /**
     * 一条结果
     */
    private class Outcome(val phase: String, val file: String, val case: String, val ok: Boolean?)

    private val mergeableExtensions = setOf(
        ".scr", ".def", ".loot", ".phx", ".ppfx", ".ares", ".mpcloth", ".gpufx", ".chs", ".scd", ".xml", ".gui", ".json"
    )

    @Test
    fun mergeRealData() {
        val game = System.getProperty("probe.game") ?: System.getenv("PROBE_GAME")
        val outPath = System.getProperty("probe.out")
        Assume.assumeTrue("未指定 probe.game / probe.out，跳过真实数据回归", game != null && outPath != null)
        val out = File(outPath)
        out.mkdirs()
        val phases = System.getProperty("probe.phases", "identity,mods,synthetic").split(",").toSet()
        val modsPath = System.getProperty("probe.mods")
        val outcomes = ArrayList<Outcome>()

        File(out, "results.jsonl").bufferedWriter().use { writer ->
            fun record(phase: String, file: String, case: String, ok: Boolean?, asked: Int, error: String? = null) {
                outcomes += Outcome(phase, file, case, ok)
                var errorJson = "null"
                if (error != null) {
                    errorJson = "\"" + escape(error) + "\""
                }
                writer.write(
                    "{\"phase\":\"$phase\",\"file\":\"${escape(file)}\",\"case\":\"${escape(case)}\"," +
                        "\"ok\":$ok,\"asked\":$asked,\"error\":$errorJson}\n"
                )
            }

            BaseModManager(Path.of(game)).use { base ->
                val entries = base.indexedBaseModFileMap.values
                    .map { file: BaseFile -> file.archiveEntryName }
                    .filter { entry: String -> ("." + entry.substringAfterLast('.')).lowercase() in mergeableExtensions }
                    .sorted()

                if ("identity" in phases) {
                    for (entry in entries) {
                        val vanilla = base.extractFileContent(entry) ?: continue
                        try {
                            val (merged, asked) = mergeChain(base, entry, vanilla, listOf(vanilla))
                            record("identity", entry, "self", merged == vanilla, asked)
                        } catch (e: Throwable) {
                            record("identity", entry, "self", null, 0, e.toString())
                        }
                    }
                }

                if ("mods" in phases && modsPath != null) {
                    val modDirs = File(modsPath).listFiles().orEmpty().filter { dir: File -> dir.isDirectory }.sortedBy { dir: File -> dir.name }
                    for (modDir in modDirs) {
                        val files = modDir.walkTopDown().filter { file: File -> file.isFile }
                        for (file in files) {
                            val entry = file.relativeTo(modDir).invariantSeparatorsPath
                            if (("." + entry.substringAfterLast('.')).lowercase() !in mergeableExtensions) {
                                continue
                            }
                            val vanilla = base.extractFileContent(entry)
                            if (vanilla == null) {
                                record("mods", entry, "${modDir.name}:novanilla", null, 0)
                                continue
                            }
                            val mod = file.readText()
                            try {
                                val (merged, asked) = mergeChain(base, entry, vanilla, listOf(mod))
                                val ok = withoutWhitespace(merged) == withoutWhitespace(mod)
                                record("mods", entry, modDir.name, ok, asked)
                                if (!ok) {
                                    val target = File(out, "mods/${modDir.name}/$entry.merged")
                                    target.parentFile.mkdirs()
                                    target.writeText(merged)
                                }
                            } catch (e: Throwable) {
                                record("mods", entry, modDir.name, null, 0, e.toString())
                            }
                        }
                    }
                }

                if ("synthetic" in phases) {
                    for (entry in entries) {
                        val extension = entry.substringAfterLast('.').lowercase()
                        if (extension == "xml" || extension == "gui" || extension == "json") {
                            continue
                        }
                        val vanilla = base.extractFileContent(entry) ?: continue
                        val cases = runCatching { generateCases(vanilla) }.getOrDefault(emptyList())
                        for (case in cases) {
                            try {
                                val (merged, asked) = mergeChain(base, entry, vanilla, case.mods)
                                val ok = withoutWhitespace(merged) == withoutWhitespace(case.expected)
                                record("synthetic", entry, case.name, ok, asked)
                                if (!ok) {
                                    val dir = File(out, "synthetic/${entry.replace('/', '_')}__${case.name.replace(Regex("[^A-Za-z0-9_#-]"), "_")}")
                                    dir.mkdirs()
                                    File(dir, "merged.txt").writeText(merged)
                                    File(dir, "expected.txt").writeText(case.expected)
                                }
                            } catch (e: Throwable) {
                                record("synthetic", entry, case.name, null, 0, e.toString())
                            }
                        }
                    }
                }
            }
        }

        printSummary(outcomes)
        val baseline = System.getProperty("probe.baseline")
        if (baseline != null) {
            val regressions = regressionsAgainst(File(baseline), outcomes)
            println("从「对」变成「错」的用例：${regressions.size}")
            regressions.take(50).forEach(::println)
            assertTrue(regressions.isEmpty(), "有 ${regressions.size} 个用例从「对」变成了「错」")
        }
    }

    /**
     * 按 FileMergerEngine 的顺序合并：原版 + 第一个 MOD，再依次合并后续 MOD
     *
     * @return 合并结果和被询问的次数
     */
    private fun mergeChain(base: BaseModManager, entry: String, vanilla: String, mods: List<String>): Pair<String, Int> {
        val resolver = AcceptModResolver()
        val context = MergeContext(base, resolver)
        val fileName = entry.substringAfterLast('/')
        var accumulated = vanilla
        var accumulatedName = "data0.pak"
        mods.forEachIndexed { index, mod ->
            val modName = "mod${index + 1}.pak"
            val merger = MergerFactory.getMerger(entry, context) ?: error("不支持的文件类型：$entry")
            context.configure(entry, accumulatedName, modName, index == 0)
            accumulated = merger.merge(
                InMemoryArchiveFile(fileName, entry, mutableListOf(accumulatedName), accumulated),
                InMemoryArchiveFile(fileName, entry, mutableListOf(modName), mod),
            ).mergedContent
            accumulatedName = modName
        }
        return accumulated to resolver.asked
    }

    private fun printSummary(outcomes: List<Outcome>) {
        val groups = outcomes.groupBy { outcome: Outcome -> outcome.phase + "/" + outcome.case.substringBefore('-').substringBefore(':') }
        for (group in groups.toSortedMap()) {
            val ok = group.value.count { outcome: Outcome -> outcome.ok == true }
            val bad = group.value.count { outcome: Outcome -> outcome.ok == false }
            val other = group.value.size - ok - bad
            println("${group.key}: 通过 $ok，不符合 $bad，跳过或异常 $other")
        }
    }

    /**
     * 与另一次运行的结果对比，找出在那次通过、这次不通过的用例
     */
    private fun regressionsAgainst(baseline: File, outcomes: List<Outcome>): List<String> {
        val pattern = Regex("\"phase\":\"([^\"]*)\",\"file\":\"((?:[^\"\\\\]|\\\\.)*)\",\"case\":\"((?:[^\"\\\\]|\\\\.)*)\",\"ok\":(true|false|null)")
        // 同一文件里可能生成同名用例，按「第几次出现」区分，避免同名用例互相顶替
        val baselineOccurrences = HashMap<String, Int>()
        val passedBefore = HashSet<String>()
        baseline.forEachLine { line: String ->
            val match = pattern.find(line)
            if (match != null) {
                val key = match.groupValues[1] + "|" + match.groupValues[2] + "|" + match.groupValues[3]
                val occurrence = baselineOccurrences.merge(key, 1, Int::plus)!!
                if (match.groupValues[4] == "true") {
                    passedBefore += "$key#$occurrence"
                }
            }
        }
        val occurrences = HashMap<String, Int>()
        val regressions = ArrayList<String>()
        for (outcome in outcomes) {
            val key = outcome.phase + "|" + escape(outcome.file) + "|" + escape(outcome.case)
            val occurrence = occurrences.merge(key, 1, Int::plus)!!
            if (outcome.ok != true && "$key#$occurrence" in passedBefore) {
                regressions += "$key#$occurrence"
            }
        }
        return regressions
    }

    /**
     * 从原版 SCR 中挑出重复的函数块家族（函数名和第一个参数都相同），构造两个 MOD 的修改场景
     */
    private fun generateCases(vanilla: String): List<Case> {
        val tokens = CommonTokenStream(TechlandScriptLexer(CharStreams.fromString(vanilla)))
        val parser = TechlandScriptParser(tokens)
        parser.removeErrorListeners()
        val tree = parser.file()
        if (parser.numberOfSyntaxErrors > 0) {
            return emptyList()
        }
        val root = TechlandScrFileVisitor(tokens).visitFile(tree) as ScrContainerNode
        tokens.fill()

        fun startChar(node: ScrContainerNode): Int {
            return tokens.get(node.startTokenIndex).startIndex
        }

        fun endChar(node: ScrContainerNode): Int {
            return tokens.get(node.stopTokenIndex).stopIndex + 1
        }

        /**
         * 块体内第 [skip] 个数字后面加一位 7
         */
        fun bodyNumber(node: ScrContainerNode, skip: Int = 0): Edit? {
            var index = node.startTokenIndex
            while (index <= node.stopTokenIndex && tokens.get(index).type != TechlandScriptLexer.LBrace) {
                index++
            }
            var seen = 0
            for (i in index + 1 until node.stopTokenIndex) {
                val token = tokens.get(i)
                if (token.channel == Token.DEFAULT_CHANNEL && token.type == TechlandScriptLexer.Number) {
                    if (seen == skip) {
                        return Edit(token.startIndex, token.stopIndex + 1, token.text + "7")
                    }
                    seen++
                }
            }
            return null
        }

        val cases = ArrayList<Case>()
        var familyCount = 0

        fun visit(container: ScrContainerNode) {
            val blocks = container.childrens.values
                .filterIsInstance<ScrContainerNode>()
                .filter { block: ScrContainerNode -> block.nodeType == ScrNodeType.FUN_BLOCK }
                .sortedBy { block: ScrContainerNode -> block.startTokenIndex }
            val families = blocks.groupBy { block: ScrContainerNode -> block.name + "(" + block.arguments.firstOrNull() + ")" }
            for (family in families) {
                val members = family.value
                if (members.size < 2 || familyCount >= 4) {
                    continue
                }
                // 内容完全相同的兄弟本身无法区分，不参与
                val texts = members.map { member: ScrContainerNode -> withoutWhitespace(member.sourceText) }
                if (texts.toSet().size != texts.size) {
                    continue
                }
                val edits = members.mapNotNull { member: ScrContainerNode -> bodyNumber(member) }
                if (edits.size != members.size) {
                    continue
                }
                familyCount++
                val tag = "${family.key}x${members.size}"
                // S1：两个 MOD 各改相邻的一个
                var middle = members.size / 2
                if (members.size % 2 == 0) {
                    middle--
                }
                cases += Case(
                    "S1-two-mods-neighbours:$tag",
                    listOf(applyEdits(vanilla, edits[middle]), applyEdits(vanilla, edits[middle + 1])),
                    applyEdits(vanilla, edits[middle], edits[middle + 1])
                )
                // S2：一个 MOD 改了每一个
                cases += Case("S2-one-mod-all:$tag", listOf(applyEdits(vanilla, *edits.toTypedArray())), applyEdits(vanilla, *edits.toTypedArray()))
                // S3：MOD A 在最后一个后面加了它修改后的副本，MOD B 改第一个
                val last = members.last()
                val lastCopy = applyEdits(vanilla, edits.last()).substring(startChar(last), endChar(last) + 1)
                val addLast = Edit(endChar(last), endChar(last), "\n" + lastCopy)
                cases += Case(
                    "S3-copy-last+edit-first:$tag",
                    listOf(applyEdits(vanilla, addLast), applyEdits(vanilla, edits[0])),
                    applyEdits(vanilla, addLast, edits[0])
                )
                // S4：MOD A 在第一个后面紧跟着加了它修改后的副本，MOD B 改第二个
                val first = members.first()
                val firstCopy = applyEdits(vanilla, edits[0]).substring(startChar(first), endChar(first) + 1)
                val addFirst = Edit(endChar(first), endChar(first), "\n" + firstCopy)
                cases += Case(
                    "S4-copy-first+edit-second:$tag",
                    listOf(applyEdits(vanilla, addFirst), applyEdits(vanilla, edits[1])),
                    applyEdits(vanilla, addFirst, edits[1])
                )
                // S5：MOD A 改了每一个，MOD B 改最后一个里的另一个数字
                val second = bodyNumber(last, 1)
                if (second != null) {
                    cases += Case(
                        "S5-all+second-in-last:$tag",
                        listOf(applyEdits(vanilla, *edits.toTypedArray()), applyEdits(vanilla, second)),
                        applyEdits(vanilla, *(edits + second).toTypedArray())
                    )
                }
            }
            for (child in container.childrens.values) {
                if (child is ScrContainerNode) {
                    visit(child)
                }
            }
        }
        visit(root)
        return cases
    }

    private fun applyEdits(text: String, vararg edits: Edit): String {
        val builder = StringBuilder(text)
        for (edit in edits.sortedByDescending { edit: Edit -> edit.start }) {
            builder.replace(edit.start, edit.end, edit.text)
        }
        return builder.toString()
    }

    private fun escape(text: String): String {
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
    }

    private fun withoutWhitespace(text: String): String {
        return text.filterNot(Char::isWhitespace)
    }
}
