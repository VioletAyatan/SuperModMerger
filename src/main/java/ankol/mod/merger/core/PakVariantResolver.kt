package ankol.mod.merger.core

import ankol.mod.merger.api.PakVariantSelector
import ankol.mod.merger.core.files.ExtractedArchiveFile

/**
 * MOD 压缩包里的一个文件来源：压缩包根目录，或其中某个嵌套的 pak / zip
 *
 * @param sourceName 完整来源链，例如 `mod.zip -> dataSET1.pak`
 * @param displayName 去掉最外层 MOD 名后的来源链，例如 `dataSET1.pak`；根目录为空字符串
 * @param files 这个来源里的文件
 */
data class PakVariant(
    val sourceName: String,
    val displayName: String,
    val files: List<ExtractedArchiveFile>,
)

/**
 * 处理同一个 MOD 压缩包内多个来源包含相同路径文件的情况。
 *
 * 没有重叠时所有文件照常使用；有重叠时，把互相重叠的来源分成一组交给 [PakVariantSelector] 选择，
 * 不再像以前那样静默用最后解压的那一个。
 */
object PakVariantResolver {

    fun resolve(
        modName: String,
        entries: List<ExtractedArchiveFile>,
        selector: PakVariantSelector,
    ): LinkedHashMap<String, ExtractedArchiveFile> {
        // 按来源分组，保持解压顺序
        val bySource = LinkedHashMap<String, MutableList<ExtractedArchiveFile>>()
        for (entry in entries) {
            bySource.getOrPut(entry.getFullArchiveFileName()) { mutableListOf() }.add(entry)
        }
        val sources = bySource.keys.toList()

        // 每个路径出现在哪些来源里
        val sourcesByPath = LinkedHashMap<String, LinkedHashSet<Int>>()
        for ((i, source) in sources.withIndex()) {
            for (entry in bySource.getValue(source)) {
                sourcesByPath.getOrPut(entry.fileEntryName) { LinkedHashSet() }.add(i)
            }
        }
        val overlaps = sourcesByPath.filterValues { it.size > 1 }
        if (overlaps.isEmpty()) {
            return lastWins(entries)
        }

        // 并查集：有共同路径的来源归为一组
        val parent = IntArray(sources.size) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            return r
        }
        for (group in overlaps.values) {
            val first = find(group.first())
            for (other in group.drop(1)) {
                parent[find(other)] = first
            }
        }
        val groups = sources.indices.groupBy { find(it) }.values.filter { it.size > 1 }

        val excludedSources = HashSet<String>()
        for (group in groups) {
            val variants = group.map { i ->
                val source = sources[i]
                PakVariant(source, displayNameOf(bySource.getValue(source).first()), bySource.getValue(source))
            }
            val groupSet = group.toSet()
            val overlappingPaths = overlaps.filterValues { idx -> idx.any { it in groupSet } }.keys.toList()
            val chosen = selector.choose(modName, variants, overlappingPaths) ?: continue
            require(chosen in variants.indices) { "Invalid pak variant index: $chosen" }
            variants.forEachIndexed { i, v -> if (i != chosen) excludedSources += v.sourceName }
        }
        return lastWins(entries.filter { it.getFullArchiveFileName() !in excludedSources })
    }

    private fun lastWins(entries: List<ExtractedArchiveFile>): LinkedHashMap<String, ExtractedArchiveFile> {
        val result = LinkedHashMap<String, ExtractedArchiveFile>()
        for (entry in entries) {
            result[entry.fileEntryName] = entry
        }
        return result
    }

    private fun displayNameOf(entry: ExtractedArchiveFile): String =
        entry.archiveFileNames.drop(1).joinToString(" -> ")
}
