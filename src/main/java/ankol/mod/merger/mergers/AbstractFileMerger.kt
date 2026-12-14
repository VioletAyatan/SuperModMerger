package ankol.mod.merger.mergers

import ankol.mod.merger.core.BaseTreeNode
import ankol.mod.merger.core.SyntaxErrorListener
import ankol.mod.merger.core.files.AbstractArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.domain.MergeResult
import ankol.mod.merger.domain.ParsedResult
import org.antlr.v4.runtime.*
import org.antlr.v4.runtime.tree.ParseTree

/**
 * 文件合并器通用接口
 *
 * @param context 当前执行合并逻辑的上下文信息
 * 定义了所有文件类型合并器必须实现的方法。
 * 每个实现类负责处理一种特定的文件类型（如.scr, .xml等）。
 */
abstract class AbstractFileMerger(val context: MergeContext) {
    /**
     * 合并两个文件。
     *
     * @param accumulatedFile 第一个文件（来自Mod1）的路径。
     * @param incomingModFile 第二个文件（来自Mod2）的路径。
     * @return 一个包含合并后内容和冲突信息的 [ankol.mod.merger.domain.MergeResult] 对象。
     */
    abstract fun merge(accumulatedFile: AbstractArchiveFile, incomingModFile: AbstractArchiveFile): MergeResult

    /**
     * 解析模板：统一 CharStream/TokenStream 构建流程，子类仅提供各自语法入口和 AST 访问逻辑。
     */
    protected fun <T : BaseTreeNode, L : Lexer, P : Parser, PT : ParseTree> parseContentWithTemplate(
        content: String,
        lexerFactory: (CharStream) -> L,
        parserFactory: (CommonTokenStream) -> P,
        parseTreeFactory: (P) -> PT,
        astBuilder: (CommonTokenStream, PT) -> T
    ): ParsedResult<T> {
        val charStream = CharStreams.fromString(content)
        val lexer = lexerFactory(charStream)
        // 词法错误（如无法识别的字符）也要报告，否则只能看到它连带出来的语法错误
        lexer.addErrorListener(SyntaxErrorListener(context))
        val tokenStream = CommonTokenStream(lexer)
        val parser = parserFactory(tokenStream)
        parser.addErrorListener(SyntaxErrorListener(context))
        val parseTree = parseTreeFactory(parser)
        val astNode = astBuilder(tokenStream, parseTree)
        return ParsedResult(astNode, tokenStream)
    }

    /**
     * 不报告任何错误地试解析一遍，返回词法和语法错误的总数。
     *
     * 用来判断原版文件本身能不能被这个合并器解析：原版就解析不了的文件（二进制、YAML 等扩展名是 .scr
     * 但内容不是脚本的文件）不能做智能合并。默认返回 0，即不检查。
     */
    open fun countSyntaxErrors(content: String): Int = 0

    /**
     * [countSyntaxErrors] 的通用实现，子类只需提供各自的词法、语法和入口规则
     */
    protected fun <L : Lexer, P : Parser> countSyntaxErrorsWith(
        content: String,
        lexerFactory: (CharStream) -> L,
        parserFactory: (CommonTokenStream) -> P,
        parseTreeFactory: (P) -> ParseTree
    ): Int {
        // 二进制内容里会有 NUL 字符，脚本文本里不会出现
        if (content.indexOf('\u0000') >= 0) {
            return 1
        }
        var count = 0
        val counter = object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String?,
                e: RecognitionException?
            ) {
                count++
            }
        }
        val lexer = lexerFactory(CharStreams.fromString(content))
        lexer.removeErrorListeners()
        lexer.addErrorListener(counter)
        val parser = parserFactory(CommonTokenStream(lexer))
        parser.removeErrorListeners()
        parser.addErrorListener(counter)
        parseTreeFactory(parser)
        return count
    }
}
