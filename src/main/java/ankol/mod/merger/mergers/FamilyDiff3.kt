package ankol.mod.merger.mergers

import com.github.difflib.DiffUtils
import com.github.difflib.patch.AbstractDelta

/**
 * 重复家族的三方合并（diff3）。
 *
 * 家族指同一容器中只能靠位置区分的一组兄弟节点，例如 30 个 `<level id="1">`，或同名的函数调用。
 * 本类不去猜「MOD 里的这个节点对应原版的哪一个」，而是让累积结果和当前 MOD 各自与原版做 diff，
 * 得到各自改动了原版的哪些段，再按原版下标合并两边的改动：
 *
 * - 等长的改动（n 个换成 n 个）按位置一一配对，交给合并器逐节点比较；
 * - 不等长的改动（n 个换成 m 个，n、m 都大于 0）是一个整体的「段」：只有一边改了就整段采用，
 *   两边都改了同一段就整段询问用户；
 * - 纯插入作为新增节点；纯删除交给合并器的删除流程。
 *
 * 没有原版时，直接比较累积结果和当前 MOD：等长改动按位置配对，不等长改动整段询问用户。
 */
internal object FamilyDiff3 {
    /**
     * 家族成员
     *
     * @param text 去掉空白后的完整文本
     * @param identity 能标识该成员的值，没有则为 null；两个成员都有 identity 时按 identity 判断是否为同一个，否则按文本判断。
     * 同一版本中重复出现的 identity 无法区分成员，会被忽略
     */
    class Member(val text: String, val identity: String?)

    /**
     * 段的处理方式
     */
    enum class RangeMode {
        /**
         * 只有当前 MOD 改了这一段：整段替换为当前 MOD 的内容
         */
        TAKE_INCOMING,

        /**
         * 保留累积结果的这一段
         */
        KEEP_ACCUMULATED,

        /**
         * 两边都改了这一段：整段询问用户
         */
        CONFLICT,
    }

    /**
     * 作为整体处理的一段
     *
     * @param accumulated 累积结果中这一段的下标范围，可能为空
     * @param incoming 当前 MOD 中这一段的下标范围，可能为空
     * @param mode 处理方式
     */
    class Range(val accumulated: IntRange, val incoming: IntRange, val mode: RangeMode)

    /**
     * 合并结果。三个版本中 id 相同的成员是同一个节点，属于某个段的成员 id 为 null。
     *
     * id 格式：`"k"` 对应原版第 k 个（无原版时为累积结果第 k 个），`"aI"` 为累积结果新增，`"+J"` 为当前 MOD 新增。
     *
     * @param vanillaIds 原版各成员的 id
     * @param accumulatedIds 累积结果各成员的 id
     * @param incomingIds 当前 MOD 各成员的 id
     * @param insertAnchors 当前 MOD 新增成员的插入位置：下标 → 应插在其后的累积结果成员下标
     * @param ranges 作为整体处理的段
     */
    class Result(
        val vanillaIds: List<String?>,
        val accumulatedIds: List<String?>,
        val incomingIds: List<String?>,
        val insertAnchors: Map<Int, Int>,
        val ranges: List<Range>,
    )

    /**
     * 一边相对于原版的改动
     *
     * @param paired 原版第 k 个对应的成员下标，被删除或属于不等长改动时为 -1
     * @param deleted 原版第 k 个是否被删除
     * @param mixed 不等长改动
     * @param inserts 纯插入：原版间隙 p（第 p 个之前）→ 插入的成员下标，按顺序排列
     */
    private class SideChanges(
        val members: List<Member>,
        val paired: IntArray,
        val deleted: BooleanArray,
        val mixed: List<Block>,
        val inserts: Map<Int, List<Int>>,
    )

    /**
     * 不等长改动：原版 [vanillaFrom, vanillaTo) 换成了成员 [sideFrom, sideTo)
     */
    private class Block(val vanillaFrom: Int, val vanillaTo: Int, val sideFrom: Int, val sideTo: Int)

    /**
     * 原版范围 [from, to)，其中的改动作为整体处理
     */
    private class Region(val from: Int, val to: Int) {
        /**
         * 间隙 [gap]（原版第 gap 个之前）是否在范围内部
         */
        fun contains(gap: Int): Boolean {
            return gap > from && gap < to
        }
    }

    /**
     * 合并一个家族的三个版本。
     *
     * @param vanilla 原版中的家族；没有原版文件或原版没有这个容器时为 null
     * @param accumulated 累积结果中的家族
     * @param incoming 当前 MOD 中的家族
     * @return 各成员的 id 和作为整体处理的段
     */
    fun merge(vanilla: List<Member>?, accumulated: List<Member>, incoming: List<Member>): Result {
        if (vanilla == null) {
            return mergeWithoutVanilla(uniqueIdentities(accumulated), uniqueIdentities(incoming))
        }
        return mergeWithVanilla(uniqueIdentities(vanilla), uniqueIdentities(accumulated), uniqueIdentities(incoming))
    }

    /**
     * 去掉同一版本中重复出现的 identity
     */
    private fun uniqueIdentities(members: List<Member>): List<Member> {
        val counts = members.mapNotNull { member: Member -> member.identity }.groupingBy { it }.eachCount()
        if (counts.values.all { it == 1 }) {
            return members
        }
        return members.map { member: Member ->
            if (member.identity != null && counts.getValue(member.identity) > 1) {
                Member(member.text, null)
            } else {
                member
            }
        }
    }

    private fun mergeWithVanilla(vanilla: List<Member>, accumulated: List<Member>, incoming: List<Member>): Result {
        val rawAccumulated = changesOf(vanilla, accumulated)
        val rawIncoming = changesOf(vanilla, incoming)
        val regions = regionsOf(rawAccumulated, rawIncoming)
        val accumulatedChanges = withMoves(vanilla, rawAccumulated, regions)
        val incomingChanges = withMoves(vanilla, rawIncoming, regions)

        val vanillaIds = arrayOfNulls<String>(vanilla.size)
        val accumulatedIds = arrayOfNulls<String>(accumulated.size)
        val incomingIds = arrayOfNulls<String>(incoming.size)
        val ranges = ArrayList<Range>()
        val inRegion = BooleanArray(vanilla.size)

        for (region in regions) {
            val from = region.from
            val to = region.to
            for (k in from until to) {
                inRegion[k] = true
            }
            val accumulatedSlice = sliceOf(accumulatedChanges, from, to)
            val incomingSlice = sliceOf(incomingChanges, from, to)
            val accumulatedRewrote = accumulatedChanges.mixed.any { block: Block -> block.vanillaFrom >= from && block.vanillaTo <= to }
            val incomingRewrote = incomingChanges.mixed.any { block: Block -> block.vanillaFrom >= from && block.vanillaTo <= to }
            var mode = when {
                incomingRewrote && !accumulatedRewrote -> {
                    if (isTouched(accumulatedChanges, vanilla, from, to)) {
                        RangeMode.CONFLICT
                    } else {
                        RangeMode.TAKE_INCOMING
                    }
                }

                accumulatedRewrote && !incomingRewrote -> {
                    if (isTouched(incomingChanges, vanilla, from, to)) {
                        RangeMode.CONFLICT
                    } else {
                        RangeMode.KEEP_ACCUMULATED
                    }
                }

                textOf(accumulated, accumulatedSlice) == textOf(incoming, incomingSlice) -> RangeMode.KEEP_ACCUMULATED
                else -> RangeMode.CONFLICT
            }
            // 一边已经把整段删掉：累积结果删掉的保持删除，当前 MOD 删掉的保留累积结果的改写
            if (mode == RangeMode.CONFLICT && (accumulatedSlice.isEmpty() || incomingSlice.isEmpty())) {
                mode = RangeMode.KEEP_ACCUMULATED
            }
            ranges += Range(accumulatedSlice, incomingSlice, mode)
        }

        // 不在段内的原版成员：两边对应的成员与它同 id
        for (k in vanilla.indices) {
            if (inRegion[k]) {
                continue
            }
            vanillaIds[k] = "$k"
            val accumulatedIndex = accumulatedChanges.paired[k]
            if (accumulatedIndex >= 0) {
                accumulatedIds[accumulatedIndex] = "$k"
            }
            val incomingIndex = incomingChanges.paired[k]
            if (incomingIndex >= 0) {
                incomingIds[incomingIndex] = "$k"
            }
        }

        // 不在段内的纯插入
        val insertAnchors = HashMap<Int, Int>()
        val gaps = (accumulatedChanges.inserts.keys + incomingChanges.inserts.keys).toSortedSet()
        for (gap in gaps) {
            if (regions.any { region: Region -> region.contains(gap) }) {
                continue
            }
            val accumulatedInserts = accumulatedChanges.inserts[gap].orEmpty()
            for (index in accumulatedInserts) {
                accumulatedIds[index] = "a$index"
            }
            val incomingInserts = incomingChanges.inserts[gap] ?: continue
            val used = HashSet<Int>()
            for (index in incomingInserts) {
                // 两边插入了相同的成员：只保留一个
                val same = accumulatedInserts.firstOrNull { accumulatedIndex ->
                    accumulatedIndex !in used && isSame(accumulated[accumulatedIndex], incoming[index])
                }
                if (same != null) {
                    used += same
                    incomingIds[index] = "a$same"
                } else {
                    incomingIds[index] = "+$index"
                    // 两边在同一位置插入了不同的成员：都保留，累积结果的在前
                    if (!accumulatedInserts.isEmpty()) {
                        insertAnchors[index] = accumulatedInserts.last()
                    }
                }
            }
        }
        return Result(vanillaIds.toList(), accumulatedIds.toList(), incomingIds.toList(), insertAnchors, ranges)
    }

    /**
     * 没有原版时直接比较累积结果和当前 MOD；累积结果的下标作为 id
     */
    private fun mergeWithoutVanilla(accumulated: List<Member>, incoming: List<Member>): Result {
        val raw = changesOf(accumulated, incoming)
        val changes = withMoves(accumulated, raw, regionsOf(raw, raw))
        val accumulatedIds = arrayOfNulls<String>(accumulated.size)
        val incomingIds = arrayOfNulls<String>(incoming.size)
        val ranges = ArrayList<Range>()
        val inRange = BooleanArray(accumulated.size)
        for (block in changes.mixed) {
            for (k in block.vanillaFrom until block.vanillaTo) {
                inRange[k] = true
            }
            ranges += Range(block.vanillaFrom until block.vanillaTo, block.sideFrom until block.sideTo, RangeMode.CONFLICT)
        }
        for (k in accumulated.indices) {
            if (inRange[k]) {
                continue
            }
            accumulatedIds[k] = "$k"
            if (changes.paired[k] >= 0) {
                incomingIds[changes.paired[k]] = "$k"
            }
        }
        for (indices in changes.inserts.values) {
            for (index in indices) {
                incomingIds[index] = "+$index"
            }
        }
        return Result(emptyList(), accumulatedIds.toList(), incomingIds.toList(), emptyMap(), ranges)
    }

    /**
     * 用 diff 求出 [side] 相对于 [base] 的改动。
     *
     * diff 只求最少的增删：成员都没有 identity、数量没变但有增删时，改为按位置一一配对，视为原地修改。
     * 例如三个 level 的值整体后移一位，diff 会认为删了第一个、在末尾加了一个。
     */
    private fun changesOf(base: List<Member>, side: List<Member>): SideChanges {
        val changes = diffOf(base, side)
        val hasIdentity = base.any { member: Member -> member.identity != null } || side.any { member: Member -> member.identity != null }
        val restructured = changes.deleted.any { it } || changes.inserts.isNotEmpty() || changes.mixed.isNotEmpty()
        if (base.size == side.size && !hasIdentity && restructured) {
            val paired = IntArray(base.size) { it }
            return SideChanges(side, paired, BooleanArray(base.size), emptyList(), emptyMap())
        }
        return changes
    }

    /**
     * 被删除的成员与插入的相同成员配对，视为位置移动，不当作删除再新增。段内的成员和插入不参与。
     */
    private fun withMoves(base: List<Member>, changes: SideChanges, regions: List<Region>): SideChanges {
        if (changes.inserts.isEmpty() || changes.deleted.none { it }) {
            return changes
        }
        val paired = changes.paired.copyOf()
        val deleted = changes.deleted.copyOf()
        val inserts = changes.inserts.mapValuesTo(HashMap()) { it.value.toMutableList() }
        val movable = inserts.filterKeys { gap -> regions.none { region: Region -> region.contains(gap) } }.values
        for (k in base.indices) {
            if (!deleted[k] || regions.any { region: Region -> k >= region.from && k < region.to }) {
                continue
            }
            for (indices in movable) {
                val moved = indices.firstOrNull { isSame(base[k], changes.members[it]) } ?: continue
                indices.remove(moved)
                paired[k] = moved
                deleted[k] = false
                break
            }
        }
        inserts.values.removeIf { it.isEmpty() }
        return SideChanges(changes.members, paired, deleted, changes.mixed, inserts)
    }

    /**
     * diff 的原始结果
     */
    private fun diffOf(base: List<Member>, side: List<Member>): SideChanges {
        val paired = IntArray(base.size) { -1 }
        val deleted = BooleanArray(base.size)
        val mixed = ArrayList<Block>()
        val inserts = HashMap<Int, List<Int>>()
        val patch = DiffUtils.diff(base, side) { first: Member, second: Member -> isSame(first, second) }

        var basePosition = 0
        var sidePosition = 0
        for (delta in patch.deltas.sortedBy { delta: AbstractDelta<Member> -> delta.source.position }) {
            // diff 只给出改动，改动之间的部分是相同的
            while (basePosition < delta.source.position) {
                paired[basePosition++] = sidePosition++
            }
            val n = delta.source.size()
            val m = delta.target.size()
            when {
                n == 0 -> inserts[basePosition] = (sidePosition until sidePosition + m).toList()
                m == 0 -> {
                    for (k in basePosition until basePosition + n) {
                        deleted[k] = true
                    }
                }

                n == m -> {
                    for (i in 0 until n) {
                        paired[basePosition + i] = sidePosition + i
                    }
                }

                else -> mixed += Block(basePosition, basePosition + n, sidePosition, sidePosition + m)
            }
            basePosition += n
            sidePosition += m
        }
        while (basePosition < base.size) {
            paired[basePosition++] = sidePosition++
        }
        return SideChanges(side, paired, deleted, mixed, inserts)
    }

    /**
     * 两边所有不等长改动覆盖的原版范围，重叠的合并为一个，按起点排序
     */
    private fun regionsOf(first: SideChanges, second: SideChanges): List<Region> {
        val blocks = (first.mixed + second.mixed).sortedBy { block: Block -> block.vanillaFrom }
        val regions = ArrayList<Region>()
        for (block in blocks) {
            val last = regions.lastOrNull()
            if (last != null && block.vanillaFrom < last.to) {
                regions[regions.size - 1] = Region(last.from, maxOf(last.to, block.vanillaTo))
            } else {
                regions += Region(block.vanillaFrom, block.vanillaTo)
            }
        }
        return regions
    }

    /**
     * 一边在原版 [from, to) 范围内对应的成员下标范围：成对的成员、不等长改动的成员，以及范围内部间隙的插入
     */
    private fun sliceOf(changes: SideChanges, from: Int, to: Int): IntRange {
        var low = Int.MAX_VALUE
        var high = Int.MIN_VALUE
        fun include(index: Int) {
            low = minOf(low, index)
            high = maxOf(high, index)
        }
        for (k in from until to) {
            if (changes.paired[k] >= 0) {
                include(changes.paired[k])
            }
        }
        for (block in changes.mixed) {
            if (block.vanillaFrom >= from && block.vanillaTo <= to && block.sideTo > block.sideFrom) {
                include(block.sideFrom)
                include(block.sideTo - 1)
            }
        }
        for (entry in changes.inserts) {
            if (entry.key > from && entry.key < to) {
                entry.value.forEach(::include)
            }
        }
        if (low > high) {
            return IntRange.EMPTY
        }
        return low..high
    }

    /**
     * 一边在原版 [from, to) 范围内有没有任何改动：修改、删除、不等长改动或内部间隙的插入
     */
    private fun isTouched(changes: SideChanges, vanilla: List<Member>, from: Int, to: Int): Boolean {
        for (k in from until to) {
            if (changes.deleted[k]) {
                return true
            }
            val index = changes.paired[k]
            if (index < 0 || changes.members[index].text != vanilla[k].text) {
                return true
            }
        }
        return changes.inserts.keys.any { it > from && it < to }
    }

    private fun textOf(members: List<Member>, range: IntRange): List<String> {
        return range.map { members[it].text }
    }

    private fun isSame(first: Member, second: Member): Boolean {
        if (first.identity != null && second.identity != null) {
            return first.identity == second.identity
        }
        return first.text == second.text
    }
}
