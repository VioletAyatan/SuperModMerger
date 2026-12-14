package ankol.mod.merger.core

import ankol.mod.merger.api.PakVariantSelector
import ankol.mod.merger.core.files.ExtractedArchiveFile
import ankol.mod.merger.tools.PakManager
import ankol.mod.merger.tools.Tools
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 一个 MOD 压缩包里带多个 pak 时的处理，只用手写的条目和临时生成的压缩包
 */
class PakVariantResolverTest {

    private fun entry(path: String, vararg chain: String) =
        ExtractedArchiveFile(path.substringAfterLast('/'), path, mutableListOf(*chain))

    /** 记录被问到的内容，并按预设返回选择 */
    private class Recorder(private val answer: Int?) : PakVariantSelector {
        val asked = mutableListOf<Pair<List<String>, List<String>>>()
        override fun choose(modName: String, variants: List<PakVariant>, overlappingPaths: List<String>): Int? {
            asked += variants.map { it.displayName } to overlappingPaths
            return answer
        }
    }

    @Test
    fun pakFilesWithoutOverlapAreAllKeptWithoutAsking() {
        val entries = listOf(
            entry("scripts/a.scr", "mod.zip", "data2.pak"),
            entry("scripts/b.scr", "mod.zip", "data3.pak"),
        )
        val selector = Recorder(0)
        val result = PakVariantResolver.resolve("mod.zip", entries, selector)
        assertEquals(listOf("scripts/a.scr", "scripts/b.scr"), result.keys.toList())
        assertTrue(selector.asked.isEmpty())
    }

    @Test
    fun alternativePaksAskOnceAndOnlyTheChosenOneIsUsed() {
        val entries = listOf(
            entry("scripts/inventory.scr", "mod.zip", "dataSET1.pak"),
            entry("scripts/grabs.def", "mod.zip", "dataSET1.pak"),
            entry("scripts/inventory.scr", "mod.zip", "dataSET2.pak"),
            entry("scripts/grabs.def", "mod.zip", "dataSET2.pak"),
            entry("scripts/only_in_set2.scr", "mod.zip", "dataSET2.pak"),
            entry("scripts/inventory.scr", "mod.zip", "dataSET3.pak"),
        )
        val selector = Recorder(0)
        val result = PakVariantResolver.resolve("mod.zip", entries, selector)

        assertEquals(1, selector.asked.size)
        assertEquals(listOf("dataSET1.pak", "dataSET2.pak", "dataSET3.pak"), selector.asked[0].first)
        assertEquals(listOf("scripts/inventory.scr", "scripts/grabs.def"), selector.asked[0].second)
        // 只用 SET1：SET2、SET3 的文件（包括 SET2 独有的）都不用
        assertEquals(setOf("scripts/inventory.scr", "scripts/grabs.def"), result.keys)
        assertTrue(result.values.all { it.getFullArchiveFileName() == "mod.zip -> dataSET1.pak" })
    }

    @Test
    fun choosingUseAllKeepsTheOldLastWinsBehaviour() {
        val entries = listOf(
            entry("scripts/inventory.scr", "mod.zip", "dataSET1.pak"),
            entry("scripts/inventory.scr", "mod.zip", "dataSET2.pak"),
            entry("scripts/extra.scr", "mod.zip", "dataSET1.pak"),
        )
        val result = PakVariantResolver.resolve("mod.zip", entries, Recorder(null))
        assertEquals("mod.zip -> dataSET2.pak", result.getValue("scripts/inventory.scr").getFullArchiveFileName())
        assertEquals("mod.zip -> dataSET1.pak", result.getValue("scripts/extra.scr").getFullArchiveFileName())
    }

    @Test
    fun separateOverlapGroupsAreAskedSeparatelyAndUnrelatedPaksStay() {
        val entries = listOf(
            entry("a.scr", "mod.zip", "colorA.pak"),
            entry("a.scr", "mod.zip", "colorB.pak"),
            entry("b.scr", "mod.zip", "sizeA.pak"),
            entry("b.scr", "mod.zip", "sizeB.pak"),
            entry("c.scr", "mod.zip", "core.pak"),
        )
        val selector = Recorder(1)
        val result = PakVariantResolver.resolve("mod.zip", entries, selector)
        assertEquals(2, selector.asked.size)
        assertEquals("mod.zip -> colorB.pak", result.getValue("a.scr").getFullArchiveFileName())
        assertEquals("mod.zip -> sizeB.pak", result.getValue("b.scr").getFullArchiveFileName())
        assertEquals("mod.zip -> core.pak", result.getValue("c.scr").getFullArchiveFileName())
    }

    @Test
    fun looseFilesOverlappingANestedPakAreOfferedAsTheArchiveRoot() {
        val entries = listOf(
            entry("a.scr", "mod.zip"),
            entry("a.scr", "mod.zip", "data3.pak"),
        )
        val selector = Recorder(1)
        val result = PakVariantResolver.resolve("mod.zip", entries, selector)
        assertEquals(listOf("", "data3.pak"), selector.asked[0].first)
        assertEquals("mod.zip -> data3.pak", result.getValue("a.scr").getFullArchiveFileName())
    }

    @Test
    fun extractionKeepsEveryNestedPakCopyOfTheSamePath() {
        val sandbox = Files.createTempDirectory("pak_variant_")
        try {
            fun zipBytes(files: Map<String, String>): ByteArray {
                val bytes = ByteArrayOutputStream()
                ZipOutputStream(bytes).use { zip ->
                    for ((name, text) in files) {
                        zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
                    }
                }
                return bytes.toByteArray()
            }
            val archive = sandbox.resolve("mod.zip")
            Files.newOutputStream(archive).use { out ->
                ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(ZipEntry("dataSET1.pak")); zip.write(zipBytes(mapOf("scripts/inventory.scr" to "knife_j"))); zip.closeEntry()
                    zip.putNextEntry(ZipEntry("dataSET2.pak")); zip.write(zipBytes(mapOf("scripts/inventory.scr" to "knife_r"))); zip.closeEntry()
                }
            }

            val entries = PakManager.extractPakEntries("mod.zip", archive, sandbox.resolve("out"))
            assertEquals(2, entries.size)
            // 解压时内层包名会转成小写
            assertEquals(setOf("mod.zip -> dataset1.pak", "mod.zip -> dataset2.pak"), entries.map { it.getFullArchiveFileName() }.toSet())

            val chosen = PakVariantResolver.resolve("mod.zip", entries) { _, variants, _ ->
                variants.indexOfFirst { it.displayName == "dataset1.pak" }
            }
            assertEquals("knife_j", chosen.getValue("scripts/inventory.scr").safeGetFilePath().readText())

            // 旧接口仍然是后解压的覆盖先解压的
            val legacy = PakManager.extractPak("mod.zip", archive, sandbox.resolve("out2"))
            assertEquals(1, legacy.size)
            assertNull(legacy["scripts/missing.scr"])
        } finally {
            Tools.deleteRecursively(sandbox)
        }
    }
}
