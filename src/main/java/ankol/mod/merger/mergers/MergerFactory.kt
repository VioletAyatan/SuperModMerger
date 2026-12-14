package ankol.mod.merger.mergers

import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.mergers.json.TechlandJsonFileMerger
import ankol.mod.merger.mergers.scr.TechlandScrFileMerger
import ankol.mod.merger.mergers.xml.TechlandXmlFileMerger
import ankol.mod.merger.tools.logger
import java.util.*

/**
 * 合并器获取工厂，通过判断文件扩展名来获取对应支持的合并器
 *
 * @author Ankol
 */
object MergerFactory {
    /**
     * 合并器实例缓存
     */
    private val mergerMap: MutableMap<String, (MergeContext) -> AbstractFileMerger> = HashMap()
    private val log = logger()

    /** 使用 scr 语法的文件扩展名 */
    private val scrExtensions = listOf(".scr", ".def", ".loot", ".phx", ".ppfx", ".ares", ".mpcloth", ".gpufx", ".chs", ".scd")

    init {
        //.scr格式的合并器
        registerMerger(::TechlandScrFileMerger, *scrExtensions.toTypedArray())
        //.xml文件的合并器
        registerMerger(::TechlandXmlFileMerger, ".xml")
        //json格式合并器(.model也是json格式，但由于是模型文件，不提供支持合并)
        registerMerger(::TechlandJsonFileMerger, ".gui", ".json")
    }

    /**
     * 注册一个合并器，并关联一个或多个文件扩展名。
     *
     * @param mergerFactory 合并器创建函数。
     * @param extensions 要关联的文件扩展名（例如 .scr, .xml）。
     */
    private fun registerMerger(mergerFactory: (MergeContext) -> AbstractFileMerger, vararg extensions: String) {
        for (ext in extensions) {
            if (ext in mergerMap) {
                log.warn("检测到相同的扩展名 {}，跳过注册 {}", ext, mergerFactory.javaClass.simpleName)
            } else {
                mergerMap[ext.lowercase(Locale.getDefault())] = mergerFactory
            }
        }
    }

    /**
     * 根据文件名获取对应的合并器。
     *
     * @param fileName 文件名（包含扩展名）
     * @return 一个包含合并器实例的 [Optional]；如果找不到合适的合并器，则为空。
     */
    fun getMerger(fileName: String, context: MergeContext): AbstractFileMerger? {
        return getMerger(fileName, context, null)
    }

    /**
     * 根据文件名和内容获取对应的合并器。
     *
     * 游戏里有一些扩展名是 .scr、内容其实是 JSON 的文件（如 scripts/gameconfig/game_config.scr），
     * 这类文件按内容交给 JSON 合并器，否则用 scr 语法解析会整篇报错。
     *
     * @param fileName 文件名（包含扩展名）
     * @param contentSample 用来判断格式的内容，通常是原版文件，没有原版时用第一个 MOD 的文件；为 null 时只看扩展名
     */
    fun getMerger(fileName: String, context: MergeContext, contentSample: String?): AbstractFileMerger? {
        val extension = ("." + fileName.substringAfterLast(".")).lowercase(Locale.getDefault())
        val mergerFactory = mergerMap[extension] ?: return null
        if (contentSample != null && extension in scrExtensions && looksLikeJson(contentSample)) {
            return TechlandJsonFileMerger(context)
        }
        return mergerFactory.invoke(context)
    }

    /** scr 语法的文件里不会以 { 或 [ 开头，JSON 一定以它们开头 */
    private fun looksLikeJson(content: String): Boolean {
        val first = content.trimStart('\uFEFF', ' ', '\t', '\r', '\n').firstOrNull()
        return first == '{' || first == '['
    }
}
