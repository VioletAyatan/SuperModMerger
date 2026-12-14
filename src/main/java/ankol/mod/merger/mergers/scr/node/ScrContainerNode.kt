package ankol.mod.merger.mergers.scr.node

import ankol.mod.merger.constants.ScrNodeType
import ankol.mod.merger.core.BaseTreeNode
import ankol.mod.merger.tools.logger
import org.antlr.v4.runtime.TokenStream

/**
 * SCR容器节点，标识语法树中含有子节点的节点
 *
 * 对应到SCR语法中即为包含其他语句的代码块，如函数体、条件语句体等
 * @author Ankol
 */
class ScrContainerNode(
    signature: String,
    startTokenIndex: Int,
    stopTokenIndex: Int,
    line: Int,
    tokenStream: TokenStream,
    override val nodeType: ScrNodeType,
    override val name: String = "",
    /**
     * 参数列表
     */
    val arguments: List<String> = emptyList(),
    /**
     * 函数块块头（`Name(参数...)`）最后一个 token 即右括号的下标，不是函数块时为 -1
     */
    val headerStopTokenIndex: Int = -1,
) : AbstractScrNode(signature, startTokenIndex, stopTokenIndex, line, tokenStream) {
    private val log = logger()

    /** 只有函数块带参数列表，其余容器（sub/if/else 等）不参与参数个数匹配 */
    override val argCount: Int?
        get() = if (nodeType == ScrNodeType.FUN_BLOCK) arguments.size else null

    /**
     * 子节点映射，key 是节点签名，value 是节点对象
     */
    val childrens: MutableMap<String, BaseTreeNode> = LinkedHashMap()

    /**
     * 函数块的块头，不是函数块时为 null
     */
    val header: ScrBlockHeaderNode? by lazy(LazyThreadSafetyMode.NONE) {
        if (nodeType != ScrNodeType.FUN_BLOCK || headerStopTokenIndex < startTokenIndex) {
            return@lazy null
        }
        ScrBlockHeaderNode(this)
    }

    /**
     * 添加子节点
     *
     * 签名已被占用时（例如同一个块里两条一模一样的 `use` 语句），后来的节点改用 `签名~dup序号` 作为键，
     * 不会覆盖前一个节点；这类节点在合并时按 [duplicateBaseOf] 还原的签名归为同一个家族对齐。
     */
    fun addChild(node: BaseTreeNode) {
        if (childrens.contains(node.signature)) {
            log.debug("Repeatable siginature detected: [${node.signature}] Line: ${node.line} SourceText: ${node.sourceText}.")
            var index = 1
            while (childrens.contains("${node.signature}$DUPLICATE_MARK$index")) {
                index++
            }
            node.signature = "${node.signature}$DUPLICATE_MARK$index"
        }
        childrens[node.signature] = node
    }

    companion object {
        /**
         * 重复签名的后缀标记
         */
        const val DUPLICATE_MARK: String = "~dup"

        /**
         * 去掉 [addChild] 为重复签名加的后缀，得到原来的签名
         *
         * @param signature 节点签名
         * @return 原来的签名，没有后缀时原样返回
         */
        fun duplicateBaseOf(signature: String): String {
            val markIndex = signature.lastIndexOf(DUPLICATE_MARK)
            if (markIndex < 0) {
                return signature
            }
            val suffix = signature.substring(markIndex + DUPLICATE_MARK.length)
            if (suffix.isEmpty() || !suffix.all { it.isDigit() }) {
                return signature
            }
            return signature.substring(0, markIndex)
        }
    }

    override fun printTree(indent: String) {
        super.printTree(indent)
        for ((_, child) in childrens) {
            child.printTree("$indent  ")
        }
    }
}
