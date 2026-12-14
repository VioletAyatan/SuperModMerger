package ankol.mod.merger.mergers

import ankol.mod.merger.mergers.FamilyDiff3.RangeMode
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [FamilyDiff3] 的单元测试：每个成员用一个字符串表示，相同字符串即相同内容
 */
class FamilyDiff3Test {
    private fun members(vararg texts: String): List<FamilyDiff3.Member> {
        return texts.map { FamilyDiff3.Member(it, null) }
    }

    private fun identified(vararg pairs: Pair<String, String>): List<FamilyDiff3.Member> {
        return pairs.map { FamilyDiff3.Member(it.second, it.first) }
    }

    @Test
    fun insertInTheMiddleAndChangeElsewhereAreBothApplied() {
        // 原版 [L1, L2, L3]；累积结果在 L2 前插入了 L9；当前 MOD 把 L3 改成 L30
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), members("L1", "L9", "L2", "L3"), members("L1", "L2", "L30"))
        assertEquals(listOf("0", "a1", "1", "2"), result.accumulatedIds)
        // L30 与累积结果的 L3 同 id，交给合并器逐节点比较
        assertEquals(listOf("0", "1", "2"), result.incomingIds)
        assertTrue(result.ranges.isEmpty())
    }

    @Test
    fun insertAndChangeInTheSameRangeConflict() {
        // 累积结果把 L2 换成了 [L9, L2']（1 个变 2 个），当前 MOD 把 L2 改成了 L2''
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), members("L1", "L9", "L2'", "L3"), members("L1", "L2''", "L3"))
        val range = result.ranges.single()
        assertEquals(RangeMode.CONFLICT, range.mode)
        assertEquals(1..2, range.accumulated)
        assertEquals(1..1, range.incoming)
        assertNull(result.accumulatedIds[1])
        assertNull(result.incomingIds[1])
        assertEquals("2", result.incomingIds[2])
    }

    @Test
    fun rangeChangedOnlyByTheIncomingModIsTaken() {
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), members("L1", "L2", "L3"), members("L1", "L9", "L2'", "L3"))
        val range = result.ranges.single()
        assertEquals(RangeMode.TAKE_INCOMING, range.mode)
        assertEquals(1..1, range.accumulated)
        assertEquals(1..2, range.incoming)
    }

    @Test
    fun rangeChangedOnlyByTheAccumulatedVersionIsKept() {
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), members("L1", "L9", "L2'", "L3"), members("L1", "L2", "L30"))
        assertEquals(RangeMode.KEEP_ACCUMULATED, result.ranges.single().mode)
        assertEquals("2", result.incomingIds[2])
    }

    @Test
    fun sameRewriteOnBothSidesIsKept() {
        val rewritten = members("L1", "L9", "L2'", "L3")
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), rewritten, rewritten)
        assertEquals(RangeMode.KEEP_ACCUMULATED, result.ranges.single().mode)
    }

    @Test
    fun sameElementChangedOnBothSidesIsPaired() {
        // 两边都只改了 L2（1 个换 1 个）：同 id，由合并器在属性级别合并
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), members("L1", "L2a", "L3"), members("L1", "L2b", "L3"))
        assertEquals(listOf("0", "1", "2"), result.accumulatedIds)
        assertEquals(listOf("0", "1", "2"), result.incomingIds)
        assertTrue(result.ranges.isEmpty())
    }

    @Test
    fun identicalInsertsAreKeptOnceAndDifferentOnesAreBothKept() {
        val result = FamilyDiff3.merge(members("L1"), members("L1", "X", "Y"), members("L1", "X", "Z"))
        assertEquals(listOf("0", "a1", "a2"), result.accumulatedIds)
        assertEquals(listOf("0", "a1", "+2"), result.incomingIds)
        // Z 插在累积结果的 Y 之后
        assertEquals(mapOf(2 to 2), result.insertAnchors)
    }

    @Test
    fun deletionLeavesTheAccumulatedElementWithoutPartner() {
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), members("L1", "L2", "L3"), members("L1", "L3"))
        assertEquals(listOf("0", "1", "2"), result.accumulatedIds)
        assertEquals(listOf("0", "2"), result.incomingIds)
    }

    @Test
    fun sameCountWithoutIdentityIsPairedByPosition() {
        // 值整体后移一位：diff 会认为删了 L1、加了 L4，数量没变时按位置理解为原地修改
        val result = FamilyDiff3.merge(members("L1", "L2", "L3"), members("L1", "L2", "L3"), members("L2", "L3", "L4"))
        assertEquals(listOf("0", "1", "2"), result.incomingIds)
    }

    @Test
    fun movedElementWithIdentityIsPairedWithItself() {
        val vanilla = identified("F" to "f1", "R" to "r2", "S" to "s3")
        val swapped = identified("R" to "r2", "F" to "f1", "S" to "s3")
        val result = FamilyDiff3.merge(vanilla, vanilla, swapped)
        assertEquals(listOf("1", "0", "2"), result.incomingIds)
    }

    @Test
    fun identityPairsAChangedValue() {
        // 参数个数 > 1 的函数调用以第一个参数为 identity：改了第二个参数仍是同一个
        val vanilla = identified("a" to "P(a,1)", "b" to "P(b,1)")
        val result = FamilyDiff3.merge(vanilla, vanilla, identified("a" to "P(a,5)", "b" to "P(b,1)", "c" to "P(c,1)"))
        assertEquals(listOf("0", "1", "+2"), result.incomingIds)
    }

    @Test
    fun repeatedIdentitiesAreIgnored() {
        // identity 重复时无法区分成员，退回按文本比较：插在中间的仍是新增
        val result = FamilyDiff3.merge(
            identified("x" to "L1", "x" to "L2"),
            identified("x" to "L1", "x" to "L2"),
            identified("x" to "L1", "x" to "L9", "x" to "L2")
        )
        assertEquals(listOf("0", "+1", "1"), result.incomingIds)
    }

    @Test
    fun withoutVanillaUnequalChangesConflict() {
        val result = FamilyDiff3.merge(null, members("A", "B", "C"), members("A", "X", "Y", "C"))
        assertTrue(result.vanillaIds.isEmpty())
        val range = result.ranges.single()
        assertEquals(RangeMode.CONFLICT, range.mode)
        assertEquals(1..1, range.accumulated)
        assertEquals(1..2, range.incoming)
    }

    @Test
    fun withoutVanillaEqualChangesArePaired() {
        val result = FamilyDiff3.merge(null, members("A", "B", "C"), members("A", "B2", "C", "D"))
        assertEquals(listOf("0", "1", "2"), result.accumulatedIds)
        assertEquals(listOf("0", "1", "2", "+3"), result.incomingIds)
    }
}
