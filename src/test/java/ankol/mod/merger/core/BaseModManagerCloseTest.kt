package ankol.mod.merger.core

import ankol.mod.merger.tools.Tools
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.writeBytes
import kotlin.test.assertTrue

/**
 * 基准包的文件句柄在 close 后、以及打开中途失败时都要释放。
 * 通过 /proc/self/fd 查当前进程打开的文件，只在 Linux 上跑。用手写的小 zip，不用游戏原文件。
 */
class BaseModManagerCloseTest {
    private val tempDirs = mutableListOf<Path>()

    @After
    fun cleanup() {
        tempDirs.forEach { runCatching { Tools.deleteRecursively(it) } }
    }

    private fun tempDir(): Path = Files.createTempDirectory("smm_close_").also { tempDirs.add(it) }

    private fun writeZip(path: Path, files: Map<String, String>) {
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            for ((name, text) in files) {
                zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
            }
        }
    }

    private fun openFilesUnder(dir: Path): List<Path> {
        val fdDir = Path.of("/proc/self/fd")
        val real = dir.toRealPath()
        return fdDir.listDirectoryEntries().mapNotNull { runCatching { it.readSymbolicLink() }.getOrNull() }
            .filter { it.startsWith(real) }
    }

    @Test
    fun closeReleasesAllPakFiles() {
        assumeTrue(Path.of("/proc/self/fd").exists())
        val dir = tempDir()
        writeZip(dir.resolve("data0.pak"), mapOf("scripts/a.scr" to "A(1);"))
        writeZip(dir.resolve("data1.pak"), mapOf("scripts/b.scr" to "B(1);"))

        val manager = BaseModManager(dir)
        assertTrue(openFilesUnder(dir).isNotEmpty(), "加载后应持有基准包")
        manager.close()
        assertTrue(openFilesUnder(dir).isEmpty(), "close 后仍占用: ${openFilesUnder(dir)}")
        // 重复 close 不报错
        manager.close()
    }

    @Test
    fun failedOpenReleasesAlreadyOpenedPaks() {
        assumeTrue(Path.of("/proc/self/fd").exists())
        val dir = tempDir()
        writeZip(dir.resolve("data0.pak"), mapOf("scripts/a.scr" to "A(1);"))
        // 不是压缩包，7z 打不开
        dir.resolve("data1.pak").writeBytes(ByteArray(64) { 0x42 })
        writeZip(dir.resolve("databt.mpak"), mapOf("scripts/c.scr" to "C(1);"))

        runCatching { BaseModManager(dir).close() }
        assertTrue(openFilesUnder(dir).isEmpty(), "失败或关闭后仍占用: ${openFilesUnder(dir)}")
    }
}
