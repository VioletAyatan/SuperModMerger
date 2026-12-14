package ankol.mod.merger.domain

import ankol.mod.merger.api.ConflictResolver
import ankol.mod.merger.core.BaseModManager
import ankol.mod.merger.core.CliConflictResolver
import ankol.mod.merger.rules.DeletionPolicy
import ankol.mod.merger.rules.MergeRules
import java.util.concurrent.ConcurrentHashMap

/**
 * Mod Merging Context
 * @author Ankol
 */
class MergeContext(
    /** Base mod manager **/
    val baseModManager: BaseModManager,
    /** Conflict resolution strategy (switchable for GUI) **/
    var conflictResolver: ConflictResolver = CliConflictResolver,
    /**
     * 当前处理的文件名称（不带路径）
     */
    var currentFileName: String = "",
    var accumulatedModName: String = "",
    /**
     * 当前进行合并的mod名称
     */
    var mergeModName: String = "",
    /**
     * 是否是第一次合并
     */
    var isFirstMerge: Boolean = false,
    /**
     * 节点删除决策策略（来自合并规则配置）
     */
    val deletionPolicy: DeletionPolicy = MergeRules.builtinPolicy,
) {
    /** Merging history **/
    val mergedHistory: MergedHistory = MergedHistory()

    /** 本次合并中真正删除的节点数 */
    var deletedNodeCount: Int = 0

    /** 本次合并中 MOD 缺失、但被自动补回（或用户选择保留）的原版节点数 */
    var restoredNodeCount: Int = 0

    fun configure(mergingFileName: String, accumulatedModName: String, incomingModName: String, isFirstMerge: Boolean) {
        this.currentFileName = mergingFileName
        this.accumulatedModName = accumulatedModName
        this.mergeModName = incomingModName
        this.isFirstMerge = isFirstMerge
    }

    class MergedHistory {
        private val sources: MutableMap<String, String> = ConcurrentHashMap()
        private val deletedNodes: MutableMap<String, String> = ConcurrentHashMap()

        /**
         * 记录节点当前内容来自哪个 MOD：每次采用了某个 MOD 的内容就覆盖一次
         *
         * @param nodeKey 节点在树中的路径
         * @param modName 内容被采用的 MOD
         */
        fun markSource(nodeKey: String, modName: String) {
            sources[nodeKey] = modName
        }

        /**
         * 节点当前内容来自哪个 MOD
         *
         * @param nodeKey 节点在树中的路径
         * @return MOD 名称；节点没有被任何 MOD 改过时为 null
         */
        fun sourceOf(nodeKey: String): String? {
            return sources[nodeKey]
        }

        /** Persist an accepted deletion across the remaining sequential merge steps. */
        fun markDeleted(nodeKey: String, modName: String) {
            deletedNodes[nodeKey] = modName
        }

        /** Prevent a later, usually older, mod from silently restoring an accepted deletion. */
        fun isDeleted(nodeKey: String): Boolean = deletedNodes.containsKey(nodeKey)
    }
}
