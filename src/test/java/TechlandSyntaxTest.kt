import ankol.mod.merger.antlr.json.JSONLexer
import ankol.mod.merger.antlr.json.JSONParser
import ankol.mod.merger.antlr.scr.TechlandScriptLexer
import ankol.mod.merger.antlr.scr.TechlandScriptParser
import ankol.mod.merger.tools.logger
import org.antlr.v4.runtime.*
import org.antlr.v4.runtime.atn.ATNConfigSet
import org.antlr.v4.runtime.dfa.DFA
import org.antlr.v4.runtime.misc.Interval
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.lang3.Strings
import org.junit.Test
import tool.TestTool
import java.io.IOException
import java.io.InputStream
import java.util.*
import kotlin.io.path.Path

class TechlandSyntaxTest {
    private val log = logger()
    private val scrFileSuffix = arrayOf(".scr", ".def", ".loot", ".phx", ".ppfx", ".ares", ".mpcloth", ".gpufx", ".chs", ".scd")
    private val jsonFileSuffix = arrayOf(".model", ".gui", ".json")

    private data class Stats(
        var notSupportCount: Int,
        var notSupportFileExt: MutableSet<String>
    )

    /**
     * 遍历Techlandpak包测试
     */
    @Test
    fun test() {
        val dltbPath = TestTool.getDltbPath()
        val pakFilePath = Path(dltbPath, "ph_ft", "source", "data0.pak")
        var count: Long = 0
        val stats = Stats(0, mutableSetOf())
        try {
            ZipFile.builder().setPath(pakFilePath).get().use { zipFile ->
                val entries = zipFile.entries
                while (entries.hasMoreElements()) {
                    count++
                    val zipEntry = entries.nextElement()
                    val entryName = zipEntry.name
                    try {
                        if (zipEntry.size == 0L) {
                            log.info("文件为空，跳过处理：$entryName")
                        } else {
                            if (Strings.CI.endsWithAny(entryName, *scrFileSuffix)) {
                                log.info("zipEntry = $entryName")
                                val parser = getScrParser(zipFile.getInputStream(zipEntry)).parser!!
                                parser.file()
                            } else if (Strings.CI.endsWithAny(entryName, *jsonFileSuffix)) {
                                log.info("zipEntry = $entryName")
                                val parser = getJsonParser(zipFile.getInputStream(zipEntry), entryName)
                                parser.json()
                            } else {
                                stats.notSupportCount++
                                stats.notSupportFileExt.add(entryName.substringAfterLast("."))
                                log.warn("不支持的类型，跳过处理：$entryName")
                            }
                        }
                    } catch (e: IOException) {
                        log.error("文件：" + entryName + "处理失败，跳过！" + e.message, e)
                    }
                }
                log.info("遍历完成，总文件数：" + count + "个")
                log.info(stats.toString())
            }
        } catch (e: IOException) {
           log.error("测试失败")
        }
    }

    @Throws(IOException::class)
    private fun getScrParser(
        inputStream: InputStream
    ): ParseContext<TechlandScriptLexer, TechlandScriptParser> {
        val input = CharStreams.fromStream(inputStream)
        val lexer = TechlandScriptLexer(input)
        val tokens = CommonTokenStream(lexer)
        val parser = TechlandScriptParser(tokens)
        return ParseContext<TechlandScriptLexer, TechlandScriptParser>(input, tokens, lexer, parser)
    }

    @Throws(IOException::class)
    private fun getJsonParser(inputStream: InputStream, entryName: String?): JSONParser {
        val input = CharStreams.fromStream(inputStream)
        val lexer = JSONLexer(input)
        val tokens = CommonTokenStream(lexer)
        val parser = JSONParser(tokens)

        parser.addErrorListener(object : ANTLRErrorListener {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String?,
                e: RecognitionException?
            ) {
                val errorToken: String? = if (offendingSymbol != null) offendingSymbol.toString() else "未知"
                System.err.println("【JSON语法错误】文件: " + entryName)
                System.err.println("  位置: 第 " + line + " 行，第 " + charPositionInLine + " 列")
                System.err.println("  ���误符号: " + errorToken)
                System.err.println("  错误信息: " + msg)
                if (e != null) {
                    System.err.println("  异常类型: " + e.javaClass.getSimpleName())
                }
                System.err.println()
            }

            override fun reportAmbiguity(
                recognizer: Parser,
                dfa: DFA,
                startIndex: Int,
                stopIndex: Int,
                exact: Boolean,
                ambigAlts: BitSet?,
                configs: ATNConfigSet?
            ) {
                val tokens = recognizer.getTokenStream()
                val ambiguousText = tokens.getText(Interval(startIndex, stopIndex))
                val startToken = tokens.get(startIndex)
                System.err.println("【JSON语法二义性警告】文件: " + entryName)
                System.err.println("  位置: 第 " + startToken.getLine() + " 行")
                System.err.println("  二义性文本: " + ambiguousText)
                System.err.println("  Token范围: [" + startIndex + ", " + stopIndex + "]")
                System.err.println("  是否精确匹配: " + exact)

                // 显示具体的二义性匹配路径
                if (ambigAlts != null) {
                    System.err.println("  可能的解析路径数: " + ambigAlts.cardinality())
                    System.err.println("  具体的二义性路径:")
                    var i = ambigAlts.nextSetBit(0)
                    while (i >= 0) {
                        System.err.println("    - 路径 " + i + ": " + recognizer.getRuleNames()[dfa.atnStartState.ruleIndex] + " (alt " + i + ")")
                        i = ambigAlts.nextSetBit(i + 1)
                    }
                } else {
                    System.err.println("  可能的解析路径数: 未知")
                }

                // 显示配置集信息
                if (configs != null && !configs.isEmpty()) {
                    System.err.println("  配置集详情 (前5个):")
                    var count = 0
                    for (config in configs) {
                        if (count >= 5) break
                        System.err.println("    - 状态: " + config.state + ", Alt: " + config.alt + ", Context: " + config.context)
                        count++
                    }
                    if (configs.size > 5) {
                        System.err.println("    ... 还有 " + (configs.size - 5) + " 个配置")
                    }
                }
                System.err.println()
            }

            override fun reportAttemptingFullContext(
                recognizer: Parser,
                dfa: DFA?,
                startIndex: Int,
                stopIndex: Int,
                conflictingAlts: BitSet?,
                configs: ATNConfigSet?
            ) {
                val tokens = recognizer.getTokenStream()
                val contextText = tokens.getText(Interval(startIndex, stopIndex))
                val startToken = tokens.get(startIndex)
                println("【JSON性能提示】文件: " + entryName)
                println("  位置: 第 " + startToken.getLine() + " 行")
                println("  解析器尝试使用完整上下文进行匹配")
                println("  上下文文本: " + contextText)
                println("  Token范围: [" + startIndex + ", " + stopIndex + "]")
                println()
            }

            override fun reportContextSensitivity(
                recognizer: Parser,
                dfa: DFA?,
                startIndex: Int,
                stopIndex: Int,
                prediction: Int,
                configs: ATNConfigSet?
            ) {
                val tokens = recognizer.getTokenStream()
                val contextText = tokens.getText(Interval(startIndex, stopIndex))
                val startToken = tokens.get(startIndex)
                System.err.println("【JSON上下文敏感警告】文件: " + entryName)
                System.err.println("  位置: 第 " + startToken.getLine() + " 行")
                System.err.println("  上下文敏感文本: " + contextText)
                System.err.println("  Token范围: [" + startIndex + ", " + stopIndex + "]")
                System.err.println("  预测结果: " + prediction)
                System.err.println("  说明: JSON解析器需要上下文信息才能做出决策")
                System.err.println()
            }
        })
        return parser
    }

    @JvmRecord
    internal data class ParseContext<L : Lexer?, T : Parser?>(
        val charStream: CharStream?,
        val tokenStream: TokenStream?,
        val lexer: L?,
        val parser: T?
    )
}
