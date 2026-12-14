package ankol.mod.merger.mergers.scr.node

import ankol.mod.merger.core.BaseTreeNode

/**
 * 函数块的块头：`Name(参数...) { ... }` 中从函数名到右括号的部分。
 *
 * 函数块的签名只包含函数名和第一个参数，块头的其余参数作为这个节点单独比较、替换，块内语句照常逐条合并。
 *
 * @param block 所属的函数块
 */
class ScrBlockHeaderNode(
    val block: ScrContainerNode,
) : BaseTreeNode(block.signature, block.startTokenIndex, block.headerStopTokenIndex, block.line, block.tokenStream) {
    /**
     * 块头的参数列表，每个参数是去掉空白的原文，字符串字面量内的空白保留
     */
    val arguments: List<String>
        get() {
            return block.arguments
        }
}
