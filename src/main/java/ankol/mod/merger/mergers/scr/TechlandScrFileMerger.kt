package ankol.mod.merger.mergers.scr

import ankol.mod.merger.antlr.scr.TechlandScriptLexer
import ankol.mod.merger.antlr.scr.TechlandScriptParser
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseTreeNode
import ankol.mod.merger.core.files.AbstractArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.domain.MergeResult
import ankol.mod.merger.domain.ParsedResult
import ankol.mod.merger.exception.BusinessException
import ankol.mod.merger.mergers.*
import ankol.mod.merger.mergers.scr.node.AbstractScrNode
import ankol.mod.merger.mergers.scr.node.ScrBlockHeaderNode
import ankol.mod.merger.mergers.scr.node.ScrContainerNode
import ankol.mod.merger.mergers.scr.node.ScrFunCallNode
import ankol.mod.merger.rules.DeletionTarget
import ankol.mod.merger.rules.RuleAction
import ankol.mod.merger.tools.ConsoleColorPrinter
import ankol.mod.merger.tools.Localizations.t
import ankol.mod.merger.tools.logger
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.TokenStream
import org.antlr.v4.runtime.TokenStreamRewriter
import java.util.IdentityHashMap

class TechlandScrFileMerger(context: MergeContext) : AbstractFileMerger(context) {
    companion object {
        /**
         * 函数块块头在冲突记录、来源记录中的键后缀
         */
        private const val HEADER_KEY_SUFFIX = "(header)"
    }

    private val log = logger()

    /**
     * 标记冲突项的容器
     */
    private val conflicts = arrayListOf<ConflictRecord>()

    /**
     * 冲突记录对应的节点路径，用于在采用 MOD 内容后记录内容来源
     */
    private val conflictNodeKeys = IdentityHashMap<ConflictRecord, String>()

    private val insertOperations = arrayListOf<InsertOperation>()

    private val deletionRecords = arrayListOf<DeletionRecord>()

    /**
     * 累积文件使用的换行符，新增节点的文本沿用它，避免在 CRLF 文件里混进单独的 LF
     */
    private var lineSeparator = "\n"

    /** 规则为 ASK、等待用户确认的删除 */
    private val pendingDeletions = arrayListOf<PendingDeletion>()

    private data class PendingDeletion(val record: DeletionRecord, val nodeKey: String)

    /**
     * 插入操作记录
     */
    private data class InsertOperation(
        val tokenIndex: Int,
        val content: String,
        val previousSibling: BaseTreeNode?,
        val nodeType: NodeType = NodeType.DEFAULT
    )

    /**
     * 节点类型，用于确定插入位置的优先级
     */
    private enum class NodeType {
        IMPORT,  // import 语句 - 最高优先级，放在文件最前
        SUB,     // sub 函数声明 - 次高优先级，放在 import 之后
        DEFAULT    // 默认，无优先级
    }

    /**
     * 基准MOD（data0.pak）对应文件的语法树，用于三方对比
     */
    private var vanillaRootNode: ScrContainerNode? = null

    override fun merge(accumulatedFile: AbstractArchiveFile, incomingModFile: AbstractArchiveFile): MergeResult {
        try {
            val parsedResult = context.baseModManager.parseForm(accumulatedFile.fileEntryName) { parseContent(it) }
            // 解析基准MOD文件（如果存在）
            if (parsedResult != null) {
                vanillaRootNode = parsedResult.astNode
            }
            // 解析base和mod文件，保留TokenStream
            val accumulatedContent = accumulatedFile.getContent()
            lineSeparator = if (accumulatedContent.contains("\r\n")) "\r\n" else "\n"
            val accumulatedResult = parseContent(accumulatedContent)
            val incomingModResult = parseContent(incomingModFile.getContent())
            val accumulatedRoot = accumulatedResult.astNode
            val incomingModRoot = incomingModResult.astNode

            deepCompare(vanillaRootNode, accumulatedRoot, incomingModRoot, accumulatedRoot.signature)

            //第一个mod与原版文件的对比
            if (context.isFirstMerge && conflicts.isNotEmpty()) {
                for (record in conflicts) {
                    record.userChoice = UserChoice.MERGE_MOD
                }
            } else if (conflicts.isNotEmpty()) {
                // 正常情况下，提示用户解决冲突
                context.conflictResolver.resolveConflict(conflicts)
            }

            recordSources()

            // 规则为 ASK 的删除交给用户确认
            resolvePendingDeletions()

            return MergeResult(getMergedContent(accumulatedResult), context.mergedHistory)
        } catch (e: Exception) {
            log.error("Error during SCR file merge: ${accumulatedFile.fileName} Reason: ${e.message}", e)
            throw BusinessException("文件${accumulatedFile.fileName}合并失败")
        } finally {
            //清理状态，准备下一个文件合并
            conflicts.clear()
            conflictNodeKeys.clear()
            insertOperations.clear()
            deletionRecords.clear()
            pendingDeletions.clear()
            vanillaRootNode = null
        }
    }

    private fun deepCompare(
        vanillaContainer: ScrContainerNode?,
        accumulatedContainer: ScrContainerNode,
        incomingModContainer: ScrContainerNode,
        containerPath: String
    ) {
        // 重复节点（同名函数调用、同名同首参的函数块）按 diff3 合并，其余节点仍按签名匹配
        val aligned = ScrRepeatedNodeAligner.align(vanillaContainer, accumulatedContainer, incomingModContainer)
        val views = aligned.children
        val vanillaChildren = views.vanilla
        val accumulatedChildren = views.accumulated

        var previousSiblingInBase: BaseTreeNode? = null // 追踪前一个兄弟节点
        // 遍历 Mod 的所有子节点
        for ([signature, incomingModNode] in views.incoming) {
            try {
                val range = views.ranges[signature]
                if (range != null) {
                    // 作为整体处理的一段
                    handleRange(signature, range)
                    previousSiblingInBase = range.accumulated.lastOrNull() ?: previousSiblingInBase
                    continue
                }

                val vanillaNode = vanillaChildren?.get(signature)
                val accumulatedNode = accumulatedChildren[signature]

                if (accumulatedNode == null) {
                    // 家族成员的键对应原版下标：原版有而累积结果没有，说明已被删除
                    val deletedFamilyMember = vanillaNode != null && signature in views.familyKeys
                    if (!deletedFamilyMember && !isDeletedBefore(containerPath, signature, incomingModNode, views.familyKeys)) {
                        val anchor = views.insertAnchors[incomingModNode] ?: previousSiblingInBase
                        handleInsertion(accumulatedContainer, incomingModNode, anchor)
                    } else {
                        log.debug("Skipping restoration of previously deleted SCR node: ${containerPath}/${signature}")
                    }
                } else {
                    previousSiblingInBase = accumulatedNode // 更新前一个兄弟节点
                    //容器节点，先比较函数块块头，再递归对比块内语句
                    if (accumulatedNode is ScrContainerNode && incomingModNode is ScrContainerNode) {
                        compareHeader(vanillaNode as? ScrContainerNode, accumulatedNode, incomingModNode, signature, containerPath)
                        deepCompare(
                            vanillaNode as? ScrContainerNode,
                            accumulatedNode,
                            incomingModNode,
                            buildNodeKey(containerPath, signature)
                        )
                    }
                    //函数调用节点的对比处理
                    else if (accumulatedNode is ScrFunCallNode && incomingModNode is ScrFunCallNode) {
                        if (accumulatedNode.arguments != incomingModNode.arguments) {
                            compareChanged(vanillaNode, accumulatedNode, incomingModNode, signature, containerPath)
                        }
                    }
                    //其他类型节点直接比较文本内容
                    else if (!equalsTrimmed(accumulatedNode.sourceText, incomingModNode.sourceText)) {
                        compareChanged(vanillaNode, accumulatedNode, incomingModNode, signature, containerPath)
                    }
                }
            } catch (e: Exception) {
                log.error("Error in processing scr node with signature: '${signature}'", e)
            }
        }
        //删除节点检测
        detectDeletions(aligned, containerPath)
    }

    /**
     * 累积结果和当前 MOD 的节点内容不同时的三方判断：当前 MOD 与原版相同则保留累积结果；累积结果与原版相同则自动采用当前 MOD；
     * 两边都改了则交给用户选择。冲突提示中累积侧的 MOD 名是该节点当前内容的来源。
     */
    private fun compareChanged(
        vanillaNode: BaseTreeNode?,
        accumulatedNode: BaseTreeNode,
        incomingModNode: BaseTreeNode,
        signature: String,
        containerPath: String
    ) {
        if (isNodeSameAsOriginalNode(vanillaNode, incomingModNode)) {
            return
        }
        val nodeKey = buildNodeKey(containerPath, signature)
        val record = ConflictRecord(
            context.currentFileName,
            context.mergedHistory.sourceOf(nodeKey) ?: context.accumulatedModName,
            context.mergeModName,
            signature,
            accumulatedNode,
            incomingModNode
        )
        // 累积结果与原版一致，自动采用当前 MOD
        if (isNodeSameAsOriginalNode(vanillaNode, accumulatedNode)) {
            record.userChoice = UserChoice.MERGE_MOD
        }
        conflicts.add(record)
        conflictNodeKeys[record] = nodeKey
    }

    /**
     * 比较函数块的块头（函数名到右括号）。签名只含函数名和第一个参数，其余参数在这里按三方规则比较：
     * 只有一方改了就采用，两边改成不同的值就询问用户。块头作为独立节点替换，不影响块内语句的合并。
     *
     * @param vanillaBlock 原版中的函数块，没有时为 null
     * @param accumulatedBlock 累积结果中的函数块
     * @param incomingBlock 当前 MOD 中的函数块
     * @param signature 函数块在容器中的键
     * @param containerPath 所在容器的路径
     */
    private fun compareHeader(
        vanillaBlock: ScrContainerNode?,
        accumulatedBlock: ScrContainerNode,
        incomingBlock: ScrContainerNode,
        signature: String,
        containerPath: String
    ) {
        val accumulatedHeader = accumulatedBlock.header ?: return
        val incomingHeader = incomingBlock.header ?: return
        if (accumulatedHeader.arguments == incomingHeader.arguments) {
            return
        }
        compareChanged(vanillaBlock?.header, accumulatedHeader, incomingHeader, "$signature$HEADER_KEY_SUFFIX", containerPath)
    }

    /**
     * 冲突解决后，记录被采用的 MOD 内容的来源
     */
    private fun recordSources() {
        for (record in conflicts) {
            val nodeKey = conflictNodeKeys[record] ?: continue
            if (record.userChoice == UserChoice.MERGE_MOD) {
                context.mergedHistory.markSource(nodeKey, record.mergeModName)
            }
        }
    }

    /**
     * 处理作为整体的一段：只有当前 MOD 改了就整段采用，两边都改了就整段询问用户
     */
    private fun handleRange(signature: String, range: RepeatedFamilyAligner.FamilyRange<BaseTreeNode>) {
        if (range.mode == FamilyDiff3.RangeMode.KEEP_ACCUMULATED) {
            return
        }
        val separator = lineSeparator + leadingIndent(range.accumulated.first())
        val record = ConflictRecord(
            context.currentFileName,
            context.accumulatedModName,
            context.mergeModName,
            signature,
            NodeSpan(range.accumulated, range.accumulatedContiguous, separator),
            NodeSpan(range.incoming, range.incomingContiguous, separator)
        )
        if (range.mode == FamilyDiff3.RangeMode.TAKE_INCOMING) {
            record.userChoice = UserChoice.MERGE_MOD
        }
        conflicts.add(record)
    }

    /**
     * 检测新 MOD 中缺失的节点，并按删除规则决定真删除、自动补回还是询问用户。
     */
    private fun detectDeletions(aligned: ScrRepeatedNodeAligner.AlignedChildren, containerPath: String) {
        val views = aligned.children
        val vanillaChildren = views.vanilla ?: return // 没有原版文件时无法区分删除和缺失，全部保留
        for ([signature, accumulatedNode] in views.accumulated) {
            if (views.incoming.containsKey(signature)) continue
            val vanillaNode = vanillaChildren[signature] ?: continue
            if (accumulatedNode !is AbstractScrNode) continue

            val action = context.deletionPolicy.decide(
                DeletionTarget(
                    filePath = context.currentFileName,
                    nodeType = accumulatedNode.nodeType,
                    name = accumulatedNode.name,
                    argCount = accumulatedNode.argCount,
                )
            )
            val nodeKey = buildNodeKey(containerPath, signature)
            when (action) {
                RuleAction.RESTORE -> {
                    context.restoredNodeCount++
                    log.debug(
                        "Restoring SCR node missing from mod: file={}, node={}, line={}, mod={}",
                        context.currentFileName, signature, accumulatedNode.line, context.mergeModName
                    )
                }

                RuleAction.DELETE, RuleAction.ASK -> {
                    val record = DeletionRecord(
                        fileName = context.currentFileName,
                        deletingModName = context.mergeModName,
                        previousModName = context.accumulatedModName,
                        signature = signature,
                        accumulatedNode = accumulatedNode,
                        isModifyDeleteConflict = isAccumulatedModifiedFromVanilla(vanillaNode, accumulatedNode),
                        userChoice = if (action == RuleAction.DELETE) UserChoice.MERGE_MOD else null
                    )
                    if (action == RuleAction.DELETE) {
                        applyDeletion(record, nodeKey)
                    } else {
                        pendingDeletions.add(PendingDeletion(record, nodeKey))
                    }
                }
            }
        }
    }

    /**
     * 统一询问规则为 ASK 的删除，用户选择删除的才真正删除
     */
    private fun resolvePendingDeletions() {
        if (pendingDeletions.isEmpty()) return
        context.conflictResolver.resolveDeletionConflicts(pendingDeletions.mapTo(mutableListOf()) { it.record })
        for ((record, nodeKey) in pendingDeletions) {
            if (record.userChoice == UserChoice.MERGE_MOD) {
                applyDeletion(record, nodeKey)
            } else {
                context.restoredNodeCount++
            }
        }
    }

    private fun applyDeletion(record: DeletionRecord, nodeKey: String) {
        deletionRecords.add(record)
        context.deletedNodeCount++
        context.mergedHistory.markDeleted(nodeKey, record.deletingModName)
        val node = record.accumulatedNode
        if (record.isModifyDeleteConflict) {
            ConsoleColorPrinter.warning(t("DELETION_MODIFY_CONFLICT_WARNING", record.previousModName))
        }
        ConsoleColorPrinter.warning(
            t("DELETION_AUTO_DELETED", record.deletingModName, node.line, node.sourceText.trim())
        )
        log.info(
            "Applying SCR deletion: file={}, node={}, line={}, mod={}",
            record.fileName, record.signature, node.line, record.deletingModName
        )
    }

    /**
     * 判断节点是否已被之前的 MOD 删除（避免后续 MOD 把它补回来）。
     *
     * 重复家族的成员不查删除历史：它们的键对应原版下标，原版有而累积结果没有就说明已被删除，调用方已经判断过；
     * 新增成员的键每次合并都不同，查历史也查不到。
     */
    private fun isDeletedBefore(
        containerPath: String,
        signature: String,
        node: BaseTreeNode,
        familyKeys: Set<String>
    ): Boolean {
        if (signature in familyKeys) {
            return false
        }
        val history = context.mergedHistory
        return history.isDeleted(buildNodeKey(containerPath, signature))
                || history.isDeleted(buildNodeKey(containerPath, node.signature))
    }

    private fun buildNodeKey(containerPath: String, signature: String): String = "$containerPath/$signature"

    /**
     * 判断 accumulated 节点相对于 vanilla 是否被修改过。
     *
     * 对容器节点优先做结构预检（子节点签名集合 + 参数列表），命中即提前返回，
     * 避免对整个容器文本做 O(N) 的 equalsTrimmed 比较。
     * 非容器节点或结构相同时回退到 isNodeSameAsOriginalNode 的文本比较。
     */
    private fun isAccumulatedModifiedFromVanilla(vanillaNode: BaseTreeNode, accumulatedNode: BaseTreeNode): Boolean {
        if (vanillaNode is ScrContainerNode && accumulatedNode is ScrContainerNode) {
            if (vanillaNode.childrens.keys != accumulatedNode.childrens.keys) return true
            if (vanillaNode.arguments != accumulatedNode.arguments) return true
        }
        return !isNodeSameAsOriginalNode(vanillaNode, accumulatedNode)
    }

    private fun getMergedContent(accumulatedResult: ParsedResult<ScrContainerNode>): String {
        val rewriter = TokenStreamRewriter(accumulatedResult.tokenStream)
        val tokenStream = accumulatedResult.tokenStream
        // 所有插入操作实际落点的 token 下标，删除范围不能吞掉这些插入
        val insertIndices = insertOperations.mapTo(HashSet()) { op ->
            op.previousSibling?.let { it.stopTokenIndex + 1 } ?: op.tokenIndex
        }
        // 处理冲突节点的替换
        for (record in conflicts) {
            if (record.userChoice == UserChoice.MERGE_MOD) {
                // 普通修改冲突：用户选择了 Mod
                val accumulatedNode = record.baseNode
                val incomingModNode = record.modNode
                if (accumulatedNode is NodeSpan) {
                    accumulatedNode.replaceWith(rewriter, incomingModNode.sourceText) { node: BaseTreeNode ->
                        deletionStartIndex(tokenStream, node, insertIndices)
                    }
                } else {
                    rewriter.replace(
                        accumulatedNode.startTokenIndex,
                        accumulatedNode.stopTokenIndex,
                        incomingModNode.sourceText
                    )
                }
            }
        }

        // 对插入操作按照优先级和位置排序
        // 优先级：IMPORT > SUB > OTHER
        // 同一优先级内按照 tokenIndex 升序排序（从前往后插入）
        val sortedOperations = insertOperations.sortedWith(compareBy<InsertOperation> { op ->
            when (op.nodeType) {
                NodeType.IMPORT -> 0
                NodeType.SUB -> 1
                NodeType.DEFAULT -> 2
            }
        }.thenBy { it.tokenIndex })

        // 落在同一位置的插入按原顺序拼接后一次插入
        val groupedInserts = LinkedHashMap<Int, StringBuilder>()
        for (op in sortedOperations) {
            if (op.previousSibling == null) {
                groupedInserts.getOrPut(op.tokenIndex) { StringBuilder() }.append(op.content)
            } else {
                //有兄弟节点的话，插在兄弟节点后面
                rewriter.insertAfter(op.previousSibling.stopTokenIndex, op.content)
            }
        }
        for ([tokenIndex, content] in groupedInserts) {
            rewriter.insertBefore(tokenIndex, content.toString())
        }

        if (deletionRecords.isNotEmpty()) {
            for (record in deletionRecords) {
                if (record.userChoice != UserChoice.MERGE_MOD) continue
                val node = record.accumulatedNode
                val from = deletionStartIndex(tokenStream, node, insertIndices)
                rewriter.delete(from, node.stopTokenIndex)
            }
        }

        // 获取重写后的文本
        return rewriter.text
    }

    /**
     * 删除节点时连同它前面的换行缩进一起删掉，避免留下空行。
     * 只有前一个 token 是包含换行的空白，并且删除范围内（不含起点）没有插入操作时才扩展。
     */
    private fun deletionStartIndex(tokenStream: TokenStream, node: BaseTreeNode, insertIndices: Set<Int>): Int {
        val start = node.startTokenIndex
        val previous = start - 1
        if (previous < 0) return start
        val token = tokenStream.get(previous)
        if (token.channel != Token.HIDDEN_CHANNEL) return start
        val text = token.text ?: return start
        if (text.isBlank() && text.contains('\n') && (previous + 1..node.stopTokenIndex).none { it in insertIndices }) {
            return previous
        }
        return start
    }

    private fun isNodeSameAsOriginalNode(originalNode: BaseTreeNode?, incomingModNode: BaseTreeNode): Boolean {
        // 如果没有原始基准MOD，则认为不相同
        if (vanillaRootNode == null) {
            return false
        }

        if (originalNode == null) {
            // 原始基准MOD中不存在这个节点，说明是新增的
            return false
        }

        // 对比节点内容
        return if (incomingModNode is ScrBlockHeaderNode && originalNode is ScrBlockHeaderNode) {
            // 函数块块头，对比参数
            incomingModNode.arguments == originalNode.arguments
        } else if (incomingModNode is ScrFunCallNode && originalNode is ScrFunCallNode) {
            // 函数调用节点，对比参数
            incomingModNode.arguments == originalNode.arguments
        } else {
            equalsTrimmed(incomingModNode.sourceText, originalNode.sourceText)
        }
    }

    private fun handleInsertion(
        accumulatedContainer: ScrContainerNode,
        incomingModNode: BaseTreeNode,
        previousSiblingInBase: BaseTreeNode?
    ) {
        // 根据节点签名确定节点类型
        val nodeType = when {
            incomingModNode.signature.startsWith(TechlandScrFileVisitor.IMPORT) -> NodeType.IMPORT
            incomingModNode.signature.startsWith(TechlandScrFileVisitor.SUB) -> NodeType.SUB
            else -> NodeType.DEFAULT
        }

        var newContent: String
        val newLine = lineSeparator

        // 选择合适的插入位置
        val insertPos = when (nodeType) {
            NodeType.IMPORT -> {
                // import语句需要插入在文件最顶上
                val [position, afterNode] = findInsertPositionForImport(accumulatedContainer)
                newContent = if (afterNode || previousSiblingInBase != null) {
                    "$newLine${incomingModNode.sourceText}"
                } else {
                    "${incomingModNode.sourceText}$newLine"
                }
                position
            }

            NodeType.SUB -> {
                // sub 插入到最后一个 import 之后、第一个 sub 之前
                val [position, afterNode] = findInsertPositionForSub(accumulatedContainer)
                newContent = if (afterNode) {
                    "$newLine${incomingModNode.sourceText}"
                } else {
                    "${incomingModNode.sourceText}$newLine"
                }
                insertOperations.add(InsertOperation(position, newContent, null, nodeType))
                return
            }

            NodeType.DEFAULT -> {
                val firstChild = accumulatedContainer.childrens.values.firstOrNull()
                if (previousSiblingInBase != null) {
                    // 插在前驱兄弟节点后面，另起一行并沿用它的缩进
                    newContent = "$newLine${leadingIndent(previousSiblingInBase)}${incomingModNode.sourceText}"
                    accumulatedContainer.stopTokenIndex
                } else if (firstChild != null) {
                    // 没有前驱兄弟节点时插在容器第一个子节点之前，沿用它的缩进
                    val indent = leadingIndent(firstChild)
                    newContent = "${incomingModNode.sourceText}$newLine$indent"
                    firstChild.startTokenIndex
                } else {
                    // 空容器：插在 '}' 之前，比容器多缩进一级
                    newContent = "$newLine${leadingIndent(accumulatedContainer)}    ${incomingModNode.sourceText}"
                    accumulatedContainer.stopTokenIndex
                }
            }
        }

        insertOperations.add(InsertOperation(insertPos, newContent, previousSiblingInBase, nodeType))
    }

    /**
     * 找到import语句的插入位置：在所有现有import之后，或者在第一个非import节点之前
     *
     * @return 插入位置的 token 下标，以及该位置是否紧跟在已有节点之后
     */
    private fun findInsertPositionForImport(container: ScrContainerNode): Pair<Int, Boolean> {
        var lastImportStopIndex: Int? = null

        for ((_, node) in container.childrens) {
            if (node.signature.startsWith("${TechlandScrFileVisitor.IMPORT}:")) {
                lastImportStopIndex = node.stopTokenIndex
            } else {
                // 遇到第一个非import节点，如果有import就插在最后import之后，否则插在该节点之前
                return lastImportStopIndex?.let { it + 1 to true } ?: (node.startTokenIndex to false)
            }
        }

        // 所有节点都是import，或者没有节点，返回容器结束位置
        return lastImportStopIndex?.let { it + 1 to true } ?: (container.stopTokenIndex to true)
    }

    /**
     * 获取节点所在行的前导缩进
     */
    private fun leadingIndent(node: BaseTreeNode): String {
        val previous = node.startTokenIndex - 1
        if (previous < 0) return ""
        val token = node.tokenStream.get(previous)
        if (token.channel != Token.HIDDEN_CHANNEL) return ""
        val text = token.text ?: return ""
        val lineBreak = text.lastIndexOf('\n')
        if (lineBreak < 0 || text.isNotBlank()) return ""
        return text.substring(lineBreak + 1)
    }

    /**
     * 找到sub函数的插入位置：在第一个sub之前；没有sub时在最后一个import之后；都没有时在第一个节点之前
     *
     * @return 插入位置的 token 下标，以及该位置是否紧跟在已有的 import 之后
     */
    private fun findInsertPositionForSub(container: ScrContainerNode): Pair<Int, Boolean> {
        var lastImportStopIndex: Int? = null
        var firstNodeStartIndex: Int? = null
        //节点树从上往下找，找到第一个sub就插在它前面
        for ((_, node) in container.childrens) {
            if (node.signature.startsWith("${TechlandScrFileVisitor.SUB}:")) {
                return node.startTokenIndex to false
            }
            if (node.signature.startsWith("${TechlandScrFileVisitor.IMPORT}:")) {
                lastImportStopIndex = node.stopTokenIndex
            }
            if (firstNodeStartIndex == null) {
                firstNodeStartIndex = node.startTokenIndex
            }
        }

        return lastImportStopIndex?.let { it + 1 to true }
            ?: ((firstNodeStartIndex ?: container.stopTokenIndex) to false)
    }

    override fun countSyntaxErrors(content: String): Int {
        return countSyntaxErrorsWith(content, ::TechlandScriptLexer, ::TechlandScriptParser, { it.file() })
    }

    private fun parseContent(content: String): ParsedResult<ScrContainerNode> {
        return parseContentWithTemplate(
            content = content,
            lexerFactory = ::TechlandScriptLexer,
            parserFactory = ::TechlandScriptParser,
            parseTreeFactory = { it.file() },
            astBuilder = { tokenStream, parseTree ->
                val visitor = TechlandScrFileVisitor(tokenStream)
                visitor.visitFile(parseTree) as ScrContainerNode
            }
        )
    }

    /**
     * 比较两段原文，忽略字符串字面量以外的空白；字符串里的空白是内容的一部分，要比较
     *
     * @param a 第一段原文
     * @param b 第二段原文
     * @return 去掉字符串外的空白后是否相同
     */
    private fun equalsTrimmed(a: String?, b: String?): Boolean {
        // 快路径：同一引用或 equals（完全一致时直接返回，避免扫描）
        if (a == b) {
            return true
        }
        if (a == null || b == null) {
            return false
        }

        var ai = 0
        var bi = 0
        val alen = a.length
        val blen = b.length
        // 两边逐字符相同，字符串字面量的状态也相同，只需记一份
        var inString = false
        var escaped = false

        while (true) {
            if (!inString) {
                // 字符串外的空白不参与比较
                while (ai < alen && Character.isWhitespace(a[ai])) {
                    ai++
                }
                while (bi < blen && Character.isWhitespace(b[bi])) {
                    bi++
                }
            }

            if (ai >= alen || bi >= blen) {
                return ai >= alen && bi >= blen
            }

            val char = a[ai]
            if (char != b[bi]) {
                return false
            }
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (char == '\\') {
                    escaped = true
                } else if (char == '"') {
                    inString = false
                }
            } else if (char == '"') {
                inString = true
            }
            ai++
            bi++
        }
    }
}
