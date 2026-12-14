package ankol.mod.merger.mergers

import ankol.mod.merger.core.BaseTreeNode
import java.util.*

/**
 * 把一个容器三个版本的子节点整理成按键对应的视图，供合并器逐键比较。
 *
 * 只能靠位置区分的兄弟节点（重复家族，例如签名相同的 XML 元素、同名的 SCR 函数调用）交给 [FamilyDiff3] 合并：
 * 同一个节点在三个版本中使用同一个对齐键；作为整体处理的段从视图中移除，改为在当前 MOD 视图中放一个段键。
 * 其余节点仍以签名作为键。视图按源文件顺序排列。
 */
internal object RepeatedFamilyAligner {
    /**
     * 作为整体处理的一段
     *
     * @param accumulated 累积结果中的节点，可能为空
     * @param incoming 当前 MOD 中的节点，可能为空
     * @param mode 处理方式
     * @param accumulatedContiguous 累积结果中这些节点之间是否没有夹着其他兄弟节点
     * @param incomingContiguous 当前 MOD 中这些节点之间是否没有夹着其他兄弟节点
     */
    class FamilyRange<N : BaseTreeNode>(
        val accumulated: List<N>,
        val incoming: List<N>,
        val mode: FamilyDiff3.RangeMode,
        val accumulatedContiguous: Boolean,
        val incomingContiguous: Boolean,
    )

    /**
     * 对齐后的视图
     *
     * @param vanilla 原版视图，没有原版容器时为 null
     * @param accumulated 累积结果视图
     * @param incoming 当前 MOD 视图，其中可能包含段键
     * @param ranges 段键 → 段
     * @param insertAnchors 当前 MOD 新增节点 → 应插在其后的累积结果节点（两边在同一位置都有新增时）
     * @param familyKeys 所有家族成员的对齐键
     * @param families 参与对齐的家族
     */
    class Aligned<N : BaseTreeNode>(
        val vanilla: Map<String, N>?,
        val accumulated: Map<String, N>,
        val incoming: Map<String, N>,
        val ranges: Map<String, FamilyRange<N>>,
        val insertAnchors: Map<N, N>,
        val familyKeys: Set<String>,
        val families: Set<String>,
    )

    /**
     * 生成三个版本的对齐视图。
     *
     * @param vanilla 原版容器的子节点，没有原版容器时为 null
     * @param accumulated 累积结果容器的子节点
     * @param incoming 当前 MOD 容器的子节点
     * @param keyOf 非家族节点在视图中的键，同一容器内唯一
     * @param familyOf 节点所属家族，不参与家族对齐时返回 null
     * @param memberOf 节点作为家族成员的内容
     * @return 对齐后的视图
     */
    fun <N : BaseTreeNode> align(
        vanilla: List<N>?,
        accumulated: List<N>,
        incoming: List<N>,
        keyOf: (N) -> String,
        familyOf: (N) -> String?,
        memberOf: (N) -> FamilyDiff3.Member,
    ): Aligned<N> {
        val vanillaNodes = vanilla?.sortedBy { node: N -> node.startTokenIndex }
        val accumulatedNodes = accumulated.sortedBy { node: N -> node.startTokenIndex }
        val incomingNodes = incoming.sortedBy { node: N -> node.startTokenIndex }

        val vanillaFamilies = vanillaNodes?.let { groupFamilies(it, familyOf) }
        val accumulatedFamilies = groupFamilies(accumulatedNodes, familyOf)
        val incomingFamilies = groupFamilies(incomingNodes, familyOf)
        // 任一版本中出现多次的家族才需要对齐
        val repeated = LinkedHashSet<String>()
        for (families in listOfNotNull(vanillaFamilies, accumulatedFamilies, incomingFamilies)) {
            for (entry in families) {
                if (entry.value.size > 1) {
                    repeated += entry.key
                }
            }
        }

        val keys = IdentityHashMap<N, String>()
        val rangeKeys = IdentityHashMap<N, String>()
        val excluded = Collections.newSetFromMap(IdentityHashMap<N, Boolean>())
        val ranges = LinkedHashMap<String, FamilyRange<N>>()
        val insertAnchors = IdentityHashMap<N, N>()
        if (repeated.isNotEmpty()) {
            // 选一个任何键都不包含的分隔符，保证对齐键不会与普通键相同
            var mark = "#"
            val allNodes = listOfNotNull(vanillaNodes, accumulatedNodes, incomingNodes).flatten()
            while (allNodes.any { node: N -> mark in keyOf(node) }) {
                mark += "#"
            }
            val accumulatedPositions = positionsOf(accumulatedNodes)
            val incomingPositions = positionsOf(incomingNodes)

            for (family in repeated) {
                val vanillaMembers = vanillaFamilies?.get(family).orEmpty()
                val accumulatedMembers = accumulatedFamilies[family].orEmpty()
                val incomingMembers = incomingFamilies[family].orEmpty()
                val result = FamilyDiff3.merge(
                    vanillaFamilies?.let { vanillaMembers.map(memberOf) },
                    accumulatedMembers.map(memberOf),
                    incomingMembers.map(memberOf)
                )
                assignKeys(vanillaMembers, result.vanillaIds, "$family$mark", keys, excluded)
                assignKeys(accumulatedMembers, result.accumulatedIds, "$family$mark", keys, excluded)
                assignKeys(incomingMembers, result.incomingIds, "$family$mark", keys, excluded)
                for (entry in result.insertAnchors) {
                    insertAnchors[incomingMembers[entry.key]] = accumulatedMembers[entry.value]
                }
                result.ranges.forEachIndexed { index, range: FamilyDiff3.Range ->
                    val accumulatedRange = range.accumulated.map { accumulatedMembers[it] }
                    val incomingRange = range.incoming.map { incomingMembers[it] }
                    // 当前 MOD 中没有节点的段不需要处理：它的结果总是保留累积结果
                    if (incomingRange.isNotEmpty()) {
                        val rangeKey = "$family${mark}R$index"
                        ranges[rangeKey] = FamilyRange(
                            accumulatedRange,
                            incomingRange,
                            range.mode,
                            isContiguous(accumulatedRange, accumulatedPositions),
                            isContiguous(incomingRange, incomingPositions)
                        )
                        rangeKeys[incomingRange.first()] = rangeKey
                    }
                }
            }
        }

        fun view(nodes: List<N>, withRanges: Boolean): Map<String, N> {
            val result = LinkedHashMap<String, N>(nodes.size)
            for (node in nodes) {
                val rangeKey = rangeKeys[node]
                if (withRanges && rangeKey != null) {
                    result[rangeKey] = node
                } else if (node !in excluded) {
                    result[keys[node] ?: keyOf(node)] = node
                }
            }
            return result
        }
        return Aligned(
            vanillaNodes?.let { view(it, false) },
            view(accumulatedNodes, false),
            view(incomingNodes, true),
            ranges,
            insertAnchors,
            keys.values.toSet(),
            repeated
        )
    }

    private fun <N : BaseTreeNode> groupFamilies(nodes: List<N>, familyOf: (N) -> String?): Map<String, List<N>> {
        val families = LinkedHashMap<String, MutableList<N>>()
        for (node in nodes) {
            val family = familyOf(node) ?: continue
            families.getOrPut(family) { ArrayList() }.add(node)
        }
        return families
    }

    /**
     * 有 id 的成员记下对齐键，id 为 null（属于某个段）的成员从视图中排除
     */
    private fun <N : BaseTreeNode> assignKeys(
        members: List<N>,
        ids: List<String?>,
        prefix: String,
        keys: IdentityHashMap<N, String>,
        excluded: MutableSet<N>,
    ) {
        members.forEachIndexed { index, node: N ->
            val id = ids.getOrNull(index)
            if (id == null) {
                excluded += node
            } else {
                keys[node] = prefix + id
            }
        }
    }

    private fun <N : BaseTreeNode> positionsOf(nodes: List<N>): IdentityHashMap<N, Int> {
        val positions = IdentityHashMap<N, Int>(nodes.size)
        nodes.forEachIndexed { index, node: N ->
            positions[node] = index
        }
        return positions
    }

    /**
     * 这些节点在容器中是否紧挨着，中间没有其他兄弟节点
     */
    private fun <N : BaseTreeNode> isContiguous(nodes: List<N>, positions: IdentityHashMap<N, Int>): Boolean {
        if (nodes.size <= 1) {
            return true
        }
        val first = positions.getValue(nodes.first())
        return nodes.withIndex().all { indexed: IndexedValue<N> -> positions.getValue(indexed.value) == first + indexed.index }
    }
}
