package ankol.mod.merger.mergers

import ankol.mod.merger.core.BaseTreeNode
import org.antlr.v4.runtime.TokenStreamRewriter

/**
 * 同一容器中作为整体处理的一段兄弟节点，用于整段替换和整段冲突。
 *
 * 起止 token 为第一个节点的开头到最后一个节点的结尾。节点之间没有其他兄弟节点（[contiguous]）时，
 * 文本就是这一段原文；否则只拼接这些节点自身的文本，中间的其他节点由合并器单独处理。
 *
 * @param nodes 段内的节点，按源文件顺序，不能为空
 * @param contiguous 节点之间是否没有夹着其他兄弟节点
 * @param separator 节点不连续时拼接文本使用的分隔符
 */
class NodeSpan(
    val nodes: List<BaseTreeNode>,
    val contiguous: Boolean,
    private val separator: String,
) : BaseTreeNode(
    nodes.first().signature,
    nodes.first().startTokenIndex,
    nodes.last().stopTokenIndex,
    nodes.first().line,
    nodes.first().tokenStream
) {
    override val sourceText: String by lazy(LazyThreadSafetyMode.NONE) {
        if (contiguous) {
            super.sourceText
        } else {
            nodes.joinToString(separator) { node: BaseTreeNode -> node.sourceText }
        }
    }

    /**
     * 把这一段替换为 [text]。
     *
     * 连续的一段直接整体替换；不连续时替换第一个节点，删除其余节点，夹在中间的其他节点不受影响。
     *
     * @param rewriter 累积结果的改写器
     * @param text 替换后的文本
     * @param deletionStart 删除一个节点时的起始 token 下标（可以把节点前的换行缩进一起删掉）
     */
    fun replaceWith(rewriter: TokenStreamRewriter, text: String, deletionStart: (BaseTreeNode) -> Int) {
        if (contiguous) {
            rewriter.replace(startTokenIndex, stopTokenIndex, text)
            return
        }
        val first = nodes.first()
        rewriter.replace(first.startTokenIndex, first.stopTokenIndex, text)
        for (node in nodes.drop(1)) {
            rewriter.delete(deletionStart(node), node.stopTokenIndex)
        }
    }
}
