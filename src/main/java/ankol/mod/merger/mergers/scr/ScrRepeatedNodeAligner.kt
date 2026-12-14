package ankol.mod.merger.mergers.scr

import ankol.mod.merger.constants.ScrNodeType
import ankol.mod.merger.core.BaseTreeNode
import ankol.mod.merger.mergers.FamilyDiff3
import ankol.mod.merger.mergers.RepeatedFamilyAligner
import ankol.mod.merger.mergers.scr.node.ScrContainerNode
import ankol.mod.merger.mergers.scr.node.ScrFunCallNode
import ankol.mod.merger.mergers.scr.node.ScrLeafNode

/**
 * SCR 重复节点对齐器。
 *
 * 同一个块里重复出现的节点，Visitor 生成的签名带有位置编号（如 `funCall:Dlc:0`、`funCall:Dlc:1`），
 * 中间插入或删除一个后，后续节点的编号整体错位。这类节点改为按家族交给 [FamilyDiff3] 合并：
 * - 同名的函数调用为一个家族；参数个数 > 1 的调用以第一个参数作为身份（与签名规则一致）；
 * - 函数名和第一个参数都相同的函数块为一个家族；
 * - 对同一个变量的赋值语句为一个家族。
 *
 * 其余节点仍以签名作为键。
 */
internal object ScrRepeatedNodeAligner {
    /**
     * 对齐结果
     *
     * @param children 三个版本的对齐视图
     */
    class AlignedChildren(
        val children: RepeatedFamilyAligner.Aligned<BaseTreeNode>,
    )

    private const val CALL_FAMILY = "call:"
    private const val BLOCK_FAMILY = "block:"
    private const val ASSIGN_FAMILY = "assign:"

    /**
     * 生成三个版本的对齐视图。
     *
     * @param vanilla 原版容器，没有时为 null
     * @param accumulated 累积结果中的容器
     * @param incoming 当前 MOD 中的容器
     * @return 对齐结果
     */
    fun align(vanilla: ScrContainerNode?, accumulated: ScrContainerNode, incoming: ScrContainerNode): AlignedChildren {
        val children = RepeatedFamilyAligner.align(
            vanilla?.childrens?.values?.toList(),
            accumulated.childrens.values.toList(),
            incoming.childrens.values.toList(),
            keyOf = { node: BaseTreeNode -> node.signature },
            familyOf = ::familyOf,
            memberOf = ::memberOf
        )
        return AlignedChildren(children)
    }

    private fun familyOf(node: BaseTreeNode): String? {
        if (node is ScrFunCallNode && node.nodeType == ScrNodeType.FUN_CALL) {
            return CALL_FAMILY + node.functionName
        }
        if (node is ScrContainerNode && node.nodeType == ScrNodeType.FUN_BLOCK) {
            return "$BLOCK_FAMILY${node.name}(${node.arguments.firstOrNull() ?: ""})"
        }
        if (node is ScrLeafNode && node.nodeType == ScrNodeType.VARIABLE_ASSIGN) {
            return ASSIGN_FAMILY + node.name
        }
        return null
    }

    private fun memberOf(node: BaseTreeNode): FamilyDiff3.Member {
        var identity: String? = null
        if (node is ScrFunCallNode && node.arguments.size > 1) {
            identity = node.arguments.first()
        }
        return FamilyDiff3.Member(node.sourceText.filterNot(Char::isWhitespace), identity)
    }
}
