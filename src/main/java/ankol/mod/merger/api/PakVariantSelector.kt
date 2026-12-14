package ankol.mod.merger.api

import ankol.mod.merger.core.PakVariant

/**
 * 一个 MOD 压缩包里有多个 pak（或松散文件和 pak 同时存在）且包含相同路径的文件时，
 * 让用户决定用哪一个。常见于作者把几套可选版本（例如 dataSET1/2/3.pak）打进同一个压缩包。
 */
fun interface PakVariantSelector {
    /**
     * @param modName MOD 压缩包名
     * @param variants 互相有重叠文件的几个来源，按解压顺序排列
     * @param overlappingPaths 在多个来源里都出现的文件路径
     * @return 选中的来源下标（只用它，同组其他来源的文件全部不用）；返回 null 表示全部使用，同一路径后面的覆盖前面的
     */
    fun choose(modName: String, variants: List<PakVariant>, overlappingPaths: List<String>): Int?
}
