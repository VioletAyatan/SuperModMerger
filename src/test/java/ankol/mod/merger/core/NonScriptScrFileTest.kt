package ankol.mod.merger.core

import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.api.PakVariantSelector
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.files.ExtractedArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.domain.MergingModInfo
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.DeletionRecord
import ankol.mod.merger.mergers.MergerFactory
import ankol.mod.merger.mergers.json.TechlandJsonFileMerger
import ankol.mod.merger.mergers.scr.TechlandScrFileMerger
import ankol.mod.merger.tools.ErrorReporter
import ankol.mod.merger.tools.TextCodec
import ankol.mod.merger.tools.TextEncoding
import ankol.mod.merger.tools.Tools
import org.junit.After
import org.junit.Test
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 扩展名是 scr 类、内容却不是普通 UTF-8 脚本的文件：UTF-16 编码、JSON 内容、二进制内容。
 * 全部用手写的片段，不用游戏原文件。
 */
class NonScriptScrFileTest {
    private val tempDirs = mutableListOf<Path>()

    @After
    fun cleanup() {
        tempDirs.forEach { runCatching { Tools.deleteRecursively(it) } }
    }

    private fun tempDir(): Path = Files.createTempDirectory("smm_non_script_").also { tempDirs.add(it) }

    private fun writeZip(path: Path, files: Map<String, ByteArray>) {
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            for ((name, bytes) in files) {
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
        }
    }

    private fun utf16(text: String) = TextCodec.encode(text, TextEncoding.UTF16LE)

    private object AcceptMod : ConflictResolver {
        override fun resolveConflict(conflicts: MutableList<ConflictRecord>) {
            conflicts.forEach { it.userChoice = UserChoice.MERGE_MOD }
        }

        override fun resolveDeletionConflicts(deletions: MutableList<DeletionRecord>) {
            deletions.forEach { it.userChoice = UserChoice.BASE_MOD }
        }
    }

    @Test
    fun textCodecKeepsTheEncodingAndBom() {
        for (encoding in TextEncoding.entries) {
            val bytes = TextCodec.encode("Icon(\"a\", 1)\r\n", encoding)
            val decoded = TextCodec.decode(bytes)
            assertEquals(encoding, decoded.encoding)
            assertEquals("Icon(\"a\", 1)\r\n", decoded.text)
            assertContentEquals(bytes, TextCodec.encode(decoded.text, decoded.encoding))
        }
        // MOD 文件里不合法的 UTF-8 和原来一样抛异常，原版文件用替换字符
        val broken = byteArrayOf('a'.code.toByte(), 0xC3.toByte(), 0x28)
        assertFailsWith<CharacterCodingException> { TextCodec.decode(broken) }
        assertEquals("a�(", TextCodec.decode(broken, strict = false).text)
    }

    @Test
    fun scrFileWithJsonContentUsesTheJsonMerger() {
        val context = MergeContext(BaseModManager(tempDir().also { writeZip(it.resolve("data0.pak"), mapOf("x.scr" to "x()".toByteArray())) }), AcceptMod)
        assertIs<TechlandJsonFileMerger>(MergerFactory.getMerger("game_config.scr", context, "\n  {\"a\": 1}"))
        assertIs<TechlandJsonFileMerger>(MergerFactory.getMerger("prototypes.scr", context, "[1, 2]"))
        assertIs<TechlandScrFileMerger>(MergerFactory.getMerger("inventory.scr", context, "Item(\"a\") {}"))
        assertIs<TechlandScrFileMerger>(MergerFactory.getMerger("inventory.scr", context))
    }

    @Test
    fun syntaxErrorCountTreatsBinaryAndOtherFormatsAsUnparsable() {
        val context = MergeContext(BaseModManager(tempDir().also { writeZip(it.resolve("data0.pak"), mapOf("x.scr" to "x()".toByteArray())) }), AcceptMod)
        val merger = TechlandScrFileMerger(context)
        assertEquals(0, merger.countSyntaxErrors("sub main()\n{\n    Param(\"a\", 1);\n}\n"))
        assertTrue(merger.countSyntaxErrors("ids:\n  - first\n") > 0)
        assertTrue(merger.countSyntaxErrors("a\u0000b") > 0)
    }

    @Test
    fun lexerErrorsInAModFileAreReportedInsteadOfCrashing() {
        val dir = tempDir()
        writeZip(dir.resolve("data0.pak"), mapOf("scripts/a.scr" to "Param(\"a\", 1);\nParam(\"b\", 2);\n".toByteArray()))
        val context = MergeContext(BaseModManager(dir), AcceptMod)
        context.configure("scripts/a.scr", "data0.pak", "mod1.pak", true)
        val before = ErrorReporter.getErrorCount()
        val merged = TechlandScrFileMerger(context).merge(
            ankol.mod.merger.core.files.InMemoryArchiveFile("a.scr", "scripts/a.scr", mutableListOf("data0.pak"), "Param(\"a\", 1);\nParam(\"b\", 2);\n"),
            ankol.mod.merger.core.files.InMemoryArchiveFile("a.scr", "scripts/a.scr", mutableListOf("mod1.pak"), "Param(\"a\", 1);\n§\nParam(\"b\", 3);\n"),
        ).mergedContent
        assertTrue(ErrorReporter.getErrorCount() > before, "词法错误应该写进错误报告")
        assertTrue(merged.contains("Param(\"b\", 3)"))
    }

    @Test
    fun exportInsideASubBodyParsesAndMerges() {
        val vanilla = "sub main()\n{\n    export float width = 0.5;\n    shape(\"A\", 1, 10)\n    {\n    }\n}\n"
        val mod = vanilla.replace("width = 0.5", "width = 0.75")
        val dir = tempDir()
        writeZip(dir.resolve("data0.pak"), mapOf("scripts/b.scr" to vanilla.toByteArray()))
        val context = MergeContext(BaseModManager(dir), AcceptMod)
        val merger = TechlandScrFileMerger(context)
        assertEquals(0, merger.countSyntaxErrors(vanilla))
        context.configure("scripts/b.scr", "data0.pak", "mod1.pak", true)
        val merged = merger.merge(
            ankol.mod.merger.core.files.InMemoryArchiveFile("b.scr", "scripts/b.scr", mutableListOf("data0.pak"), vanilla),
            ankol.mod.merger.core.files.InMemoryArchiveFile("b.scr", "scripts/b.scr", mutableListOf("mod1.pak"), mod),
        ).mergedContent
        assertTrue(merged.contains("export float width = 0.75;"), merged)
    }

    @Test
    fun unclosedBlockCommentIsStillReportedAsAnError() {
        // 未闭合的块注释不做兼容，按语法错误处理
        val context = MergeContext(BaseModManager(tempDir().also { writeZip(it.resolve("data0.pak"), mapOf("x.scr" to "x()".toByteArray())) }), AcceptMod)
        assertTrue(TechlandScrFileMerger(context).countSyntaxErrors("Param(\"a\", 1);\n/* never closed\nParam(\"b\", 2);\n") > 0)
    }

    @Test
    fun engineMergesUtf16AndJsonContentAndHandsUnparsableVanillaToTheUser() {
        val root = tempDir()
        val gameDir = root.resolve("game").also { Files.createDirectories(it) }
        val icons = "scripts/probe/icons_probe.scr"
        val config = "scripts/probe/config_probe.scr"
        val hooks = "scripts/probe/hooks_probe.scr"
        writeZip(
            gameDir.resolve("data0.pak"), linkedMapOf(
                icons to utf16("// generated\r\nIcon(\"a\", 1)\r\nIcon(\"b\", 2)\r\n"),
                config to "{\n  \"a\": 1,\n  \"b\": 2\n}\n".toByteArray(),
                hooks to byteArrayOf(0x01, 0x00, 0x7F, 0x00, 0x10),
            )
        )
        val mod1 = root.resolve("mod1.zip")
        writeZip(
            mod1, linkedMapOf(
                icons to utf16("// generated\r\nIcon(\"a\", 10)\r\nIcon(\"b\", 2)\r\n"),
                config to "{\n  \"a\": 10,\n  \"b\": 2\n}\n".toByteArray(),
                hooks to byteArrayOf(0x01, 0x00, 0x7F, 0x00, 0x11),
            )
        )
        val mod2 = root.resolve("mod2.zip")
        writeZip(
            mod2, linkedMapOf(
                icons to utf16("// generated\r\nIcon(\"a\", 1)\r\nIcon(\"b\", 20)\r\n"),
                config to "{\n  \"a\": 1,\n  \"b\": 2,\n  \"c\": 3\n}\n".toByteArray(),
                hooks to byteArrayOf(0x01, 0x00, 0x7F, 0x00, 0x12),
            )
        )

        val chosenAssets = mutableListOf<String>()
        val output = root.resolve("out/merged.pak")
        GlobalMergingStrategy.activeMode = GlobalMergingStrategy.NORMAL_MODE
        FileMergerEngine(
            listOf(MergingModInfo("mod1.zip", mod1), MergingModInfo("mod2.zip", mod2)),
            output,
            gameDir,
            conflictStrategy = AcceptMod,
            assetConflictResolver = { relPath: String, sources: MutableList<ExtractedArchiveFile>, mergedDir: Path ->
                chosenAssets += relPath
                Tools.zeroCopy(sources.last().safeGetFilePath(), mergedDir.resolve(relPath))
            },
            pakVariantSelector = PakVariantSelector { _, _, _ -> null },
        ).merge()

        ZipFile(output.toFile()).use { zip ->
            fun bytes(name: String) = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }

            val iconsOut = TextCodec.decode(bytes(icons))
            assertEquals(TextEncoding.UTF16LE, iconsOut.encoding, "UTF-16 文件要按原编码写回")
            assertTrue(iconsOut.text.contains("Icon(\"a\", 10)"), iconsOut.text)
            assertTrue(iconsOut.text.contains("Icon(\"b\", 20)"), iconsOut.text)

            val configOut = bytes(config).toString(Charsets.UTF_8)
            assertTrue(configOut.contains("\"a\": 10"), configOut)
            assertTrue(configOut.contains("\"c\": 3"), configOut)

            assertContentEquals(byteArrayOf(0x01, 0x00, 0x7F, 0x00, 0x12), bytes(hooks))
        }
        assertEquals(listOf(hooks), chosenAssets, "只有原版本身解析不了的文件交给用户选")
    }
}
