package ankol.mod.merger.mergers.xml

import ankol.mod.merger.antlr.xml.TechlandXMLLexer
import ankol.mod.merger.antlr.xml.TechlandXMLParser
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseTreeNode
import ankol.mod.merger.core.files.AbstractArchiveFile
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.domain.MergeResult
import ankol.mod.merger.domain.ParsedResult
import ankol.mod.merger.exception.BusinessException
import ankol.mod.merger.mergers.AbstractFileMerger
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.DeletionRecord
import ankol.mod.merger.mergers.FamilyDiff3
import ankol.mod.merger.mergers.NodeSpan
import ankol.mod.merger.mergers.RepeatedFamilyAligner
import ankol.mod.merger.mergers.xml.node.XmlContainerNode
import ankol.mod.merger.mergers.xml.node.XmlLeafNode
import ankol.mod.merger.mergers.xml.node.XmlNode
import ankol.mod.merger.rules.DeletionTarget
import ankol.mod.merger.rules.RuleAction
import ankol.mod.merger.tools.ConsoleColorPrinter
import ankol.mod.merger.tools.Localizations.t
import ankol.mod.merger.tools.logger
import org.antlr.v4.runtime.TokenStream
import org.antlr.v4.runtime.TokenStreamRewriter
import java.util.IdentityHashMap

/**
 * XML文件合并器
 *
 * @author Ankol
 */
class TechlandXmlFileMerger(context: MergeContext) : AbstractFileMerger(context) {
    private val log = logger()

    /**
     * 冲突项列表
     */
    private val conflicts = arrayListOf<ConflictRecord>()

    /**
     * 冲突记录对应的节点路径，用于在采用 MOD 内容后记录内容来源
     */
    private val conflictNodeKeys = IdentityHashMap<ConflictRecord, String>()

    /**
     * 新增节点记录
     */
    private data class XmlNewNode(
        val parentContainer: XmlContainerNode,
        val previousSibling: XmlNode?,
        val newNode: XmlNode
    )

    /**
     * 新增节点列表
     */
    private val newNodes = arrayListOf<XmlNewNode>()

    /**
     * 累积文件使用的换行符，新增节点的文本沿用它，避免在 CRLF 文件里混进单独的 LF
     */
    private var lineSeparator = "\n"

    /**
     * 已确认删除的节点
     */
    private val deletionRecords = arrayListOf<DeletionRecord>()

    /**
     * 规则为 ASK、等待用户确认的删除
     */
    private val pendingDeletions = arrayListOf<PendingDeletion>()

    private data class PendingDeletion(val record: DeletionRecord, val nodeKey: String)

    /**
     * 原始基准MOD对应文件的语法树
     */
    private var vanillaRootNode: XmlContainerNode? = null

    override fun merge(accumulatedFile: AbstractArchiveFile, incomingModFile: AbstractArchiveFile): MergeResult {
        try {
            val parsedResult = context.baseModManager.parseForm(accumulatedFile.fileEntryName) { parseContent(it) }
            // 解析原始基准MOD文件（如果存在）
            if (parsedResult != null) {
                vanillaRootNode = parsedResult.astNode
            }
            // 解析base和mod文件
            val accumulatedContent = accumulatedFile.getContent()
            lineSeparator = if (accumulatedContent.contains("\r\n")) "\r\n" else "\n"
            val baseResult = parseContent(accumulatedContent)
            val modResult = parseContent(incomingModFile.getContent())
            val baseRoot = baseResult.astNode
            val modRoot = modResult.astNode

            deepCompare(vanillaRootNode, baseRoot, modRoot, baseRoot.signature)

            // 第一个mod与原版文件的对比
            if (context.isFirstMerge && !conflicts.isEmpty()) {
                for (record in conflicts) {
                    record.userChoice = UserChoice.MERGE_MOD
                }
            } else if (!conflicts.isEmpty()) {
                context.conflictResolver.resolveConflict(conflicts)
            }

            // 记录被采用的 MOD 内容的来源
            for (record in conflicts) {
                val nodeKey = conflictNodeKeys[record] ?: continue
                if (record.userChoice == UserChoice.MERGE_MOD) {
                    context.mergedHistory.markSource(nodeKey, record.mergeModName)
                }
            }

            // 规则为 ASK 的删除交给用户确认
            resolvePendingDeletions()

            return MergeResult(getMergedContent(baseResult), context.mergedHistory)
        } catch (e: Exception) {
            log.error("Error during XML file merge: ${accumulatedFile.fileName} Reason: ${e.message}", e)
            throw BusinessException("文件${accumulatedFile.fileName}合并失败")
        } finally {
            // 清理状态，准备下一个文件合并
            conflicts.clear()
            conflictNodeKeys.clear()
            newNodes.clear()
            deletionRecords.clear()
            pendingDeletions.clear()
            vanillaRootNode = null
        }
    }

    /**
     * 递归对比树节点
     *
     * @param containerPath 容器在树中的路径，用于记录删除历史
     */
    private fun deepCompare(
        vanillaContainer: XmlContainerNode?,
        accumulatedContainer: XmlContainerNode,
        incomingModContainer: XmlContainerNode,
        containerPath: String
    ) {
        // 签名相同的兄弟元素按 diff3 合并，其余节点按签名匹配
        val aligned = RepeatedFamilyAligner.align(
            vanillaContainer?.children,
            accumulatedContainer.children,
            incomingModContainer.children,
            keyOf = { node: XmlNode -> node.signature },
            familyOf = { node: XmlNode -> node.signature },
            memberOf = ::memberOf
        )

        // 遍历Mod的所有子节点
        var previousSiblingInBase: XmlNode? = null // 追踪前一个兄弟节点
        for ((signature, modNode) in aligned.incoming) {
            try {
                val range = aligned.ranges[signature]
                if (range != null) {
                    // 作为整体处理的一段
                    handleRange(signature, range)
                    previousSiblingInBase = range.accumulated.lastOrNull() ?: previousSiblingInBase
                    continue
                }

                val vanillaNode = aligned.vanilla?.get(signature)

                val accumulatedNode = aligned.accumulated[signature]

                if (accumulatedNode == null) {
                    if (isDeletedBefore(aligned, containerPath, signature, vanillaNode)) {
                        log.debug("Skipping restoration of previously deleted XML node: ${containerPath}/${signature}")
                        continue
                    }
                    //新增节点，记录插入操作
                    val anchor = aligned.insertAnchors[modNode] ?: previousSiblingInBase
                    newNodes.add(XmlNewNode(accumulatedContainer, anchor, modNode))
                } else {
                    // 更新前一个兄弟节点
                    previousSiblingInBase = accumulatedNode
                    //容器节点，继续递归对比
                    if (accumulatedNode is XmlContainerNode && modNode is XmlContainerNode) {
                        deepCompare(vanillaNode as? XmlContainerNode, accumulatedNode, modNode, "$containerPath/$signature")
                    }
                    //叶子节点，对比属性和文本
                    else if (accumulatedNode is XmlLeafNode && modNode is XmlLeafNode) {
                        if (!isSameLeafValue(accumulatedNode, modNode) && !isNodeSameAsOriginalBaseMod(vanillaNode, modNode)) {
                            // 属性不同且当前 MOD 改过：冲突提示中累积侧的 MOD 名是该节点当前内容的来源
                            val nodeKey = buildNodeKey(containerPath, signature)
                            val record = ConflictRecord(
                                context.currentFileName,
                                context.mergedHistory.sourceOf(nodeKey) ?: context.accumulatedModName,
                                context.mergeModName,
                                signature,
                                accumulatedNode,
                                modNode
                            )
                            // 累积结果与原版一致，自动合并
                            if (isNodeSameAsOriginalBaseMod(vanillaNode, accumulatedNode)) {
                                record.userChoice = UserChoice.MERGE_MOD
                            }
                            conflicts.add(record)
                            conflictNodeKeys[record] = nodeKey
                        }
                    } else {
                        // 一个是容器，一个不是容器，这种情况下认为是冲突
                        if (!isNodeSameAsOriginalBaseMod(vanillaNode, modNode)) {
                            conflicts.add(
                                ConflictRecord(
                                    context.currentFileName,
                                    context.accumulatedModName,
                                    context.mergeModName,
                                    signature,
                                    accumulatedNode,
                                    modNode
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                log.error("Error in processing XML node with signature: '${signature}'", e)
            }
        }
        // 删除节点检测
        detectDeletions(aligned, containerPath)
    }

    /**
     * 处理作为整体的一段：只有当前 MOD 改了就整段采用，两边都改了就整段询问用户
     */
    private fun handleRange(signature: String, range: RepeatedFamilyAligner.FamilyRange<XmlNode>) {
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
     * 原版有、累积结果没有的节点是否已被之前的 MOD 删除（避免后续 MOD 把它补回来）
     */
    private fun isDeletedBefore(
        aligned: RepeatedFamilyAligner.Aligned<XmlNode>,
        containerPath: String,
        signature: String,
        vanillaNode: XmlNode?
    ): Boolean {
        // 家族成员的键对应原版下标：原版有而累积结果没有，说明已被删除
        if (vanillaNode != null && signature in aligned.familyKeys) {
            return true
        }
        return context.mergedHistory.isDeleted(buildNodeKey(containerPath, signature))
    }

    /**
     * 检测新 MOD 中缺失的原版节点，并按删除规则决定真删除、自动补回还是询问用户。
     */
    private fun detectDeletions(aligned: RepeatedFamilyAligner.Aligned<XmlNode>, containerPath: String) {
        val vanillaChildren = aligned.vanilla ?: return // 没有原版文件时无法区分删除和缺失，全部保留
        for ((signature, accumulatedNode) in aligned.accumulated) {
            if (aligned.incoming.containsKey(signature)) {
                continue
            }
            val vanillaNode = vanillaChildren[signature] ?: continue

            val action = context.deletionPolicy.decide(
                DeletionTarget(
                    filePath = context.currentFileName,
                    nodeType = null,
                    name = tagNameOf(accumulatedNode),
                    argCount = null,
                )
            )
            val nodeKey = buildNodeKey(containerPath, signature)
            when (action) {
                RuleAction.RESTORE -> {
                    context.restoredNodeCount++
                    log.debug(
                        "Restoring XML node missing from mod: file={}, node={}, line={}, mod={}",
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
                        isModifyDeleteConflict = withoutWhitespace(vanillaNode.sourceText) != withoutWhitespace(accumulatedNode.sourceText),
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
        if (pendingDeletions.isEmpty()) {
            return
        }
        context.conflictResolver.resolveDeletionConflicts(pendingDeletions.mapTo(mutableListOf()) { pending: PendingDeletion -> pending.record })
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
        ConsoleColorPrinter.warning(t("DELETION_AUTO_DELETED", record.deletingModName, node.line, node.sourceText.trim()))
        log.info(
            "Applying XML deletion: file={}, node={}, line={}, mod={}",
            record.fileName, record.signature, node.line, record.deletingModName
        )
    }

    private fun buildNodeKey(containerPath: String, signature: String): String {
        return "$containerPath/$signature"
    }

    /**
     * 获取合并后的内容
     */
    private fun getMergedContent(baseResult: ParsedResult<*>): String {
        val rewriter = TokenStreamRewriter(baseResult.tokenStream)
        // 所有插入操作实际落点的 token 下标，删除范围不能吞掉这些插入
        val insertIndices = newNodes.mapTo(HashSet()) { record: XmlNewNode ->
            record.previousSibling?.let { sibling: XmlNode -> sibling.stopTokenIndex + 1 } ?: leadingInsertIndex(record.parentContainer)
        }
        val deletionStart = { node: BaseTreeNode -> deletionStartIndex(baseResult.tokenStream, node, insertIndices) }

        // 处理冲突节点的替换
        for (record in conflicts) {
            if (record.userChoice == UserChoice.MERGE_MOD) {
                // 普通修改冲突：用户选择了 Mod
                val baseNode = record.baseNode
                val modNode = record.modNode
                if (baseNode is NodeSpan) {
                    baseNode.replaceWith(rewriter, modNode.sourceText, deletionStart)
                } else {
                    rewriter.replace(baseNode.startTokenIndex, baseNode.stopTokenIndex, modNode.sourceText)
                }
            }
        }

        // 处理新增节点的插入
        // 没有锚点的新节点插在容器第一个子节点之前，同一容器的多个合并成一次插入，保持文件中的原有顺序
        val leadingInserts = LinkedHashMap<XmlContainerNode, StringBuilder>()
        for (record in newNodes) {
            val previousSibling = record.previousSibling
            val newNode = record.newNode
            //有兄弟节点，插在兄弟节点后面，缩进与兄弟节点相同
            if (previousSibling != null) {
                // 用 insertAfter 插入，同一节点后的多个新节点能保持文件中的原有顺序
                rewriter.insertAfter(previousSibling.stopTokenIndex, "$lineSeparator${leadingIndent(previousSibling)}${newNode.sourceText}")
            } else {
                leadingInserts.getOrPut(record.parentContainer) { StringBuilder() }.append(newNode.sourceText).append(lineSeparator)
            }
        }
        for ((container, text) in leadingInserts) {
            val firstChild = container.children.minByOrNull { child: XmlNode -> child.startTokenIndex }
            if (firstChild != null) {
                // 第一个子节点前面已有它的缩进，新节点之后补上同样的缩进
                rewriter.insertBefore(firstChild.startTokenIndex, "$text${leadingIndent(firstChild)}")
            } else {
                rewriter.insertBefore(closingTagIndex(container), text.toString())
            }
        }

        // 处理删除
        for (record in deletionRecords) {
            if (record.userChoice != UserChoice.MERGE_MOD) {
                continue
            }
            val node = record.accumulatedNode
            rewriter.delete(deletionStart(node), node.stopTokenIndex)
        }
        return rewriter.text
    }

    /**
     * 没有锚点的新节点在累积结果中的插入位置：容器第一个子节点的起点，没有子节点时为结束标签
     */
    private fun leadingInsertIndex(container: XmlContainerNode): Int {
        val firstChild = container.children.minByOrNull { child: XmlNode -> child.startTokenIndex }
        return firstChild?.startTokenIndex ?: closingTagIndex(container)
    }

    /**
     * xml容器的结束标签是>，然而实际需要插入在<之前，这里需要继续搜索前面的token索引
     * TODO: 这里的逻辑后面看看还有没有更好的解决方法
     */
    private fun closingTagIndex(container: XmlContainerNode): Int {
        var stopTokenIndex = container.stopTokenIndex
        while (container.tokenStream.get(stopTokenIndex).type != TechlandXMLLexer.OPEN) {
            stopTokenIndex--
        }
        return stopTokenIndex
    }

    /**
     * 删除节点时连同它前面的换行缩进一起删掉，避免留下空行。
     * 只有前一个 token 是包含换行的空白，并且删除范围内（不含起点）没有插入操作时才扩展。
     */
    private fun deletionStartIndex(tokenStream: TokenStream, node: BaseTreeNode, insertIndices: Set<Int>): Int {
        val start = node.startTokenIndex
        val previous = start - 1
        if (previous < 0) {
            return start
        }
        val text = tokenStream.get(previous).text ?: return start
        if (text.isBlank() && text.contains('\n') && (previous + 1..node.stopTokenIndex).none { it in insertIndices }) {
            return previous
        }
        return start
    }

    /**
     * 节点所在行的前导缩进
     */
    private fun leadingIndent(node: BaseTreeNode): String {
        val previous = node.startTokenIndex - 1
        if (previous < 0) {
            return ""
        }
        val text = node.tokenStream.get(previous).text ?: return ""
        val lineBreak = text.lastIndexOf('\n')
        if (lineBreak < 0 || text.isNotBlank()) {
            return ""
        }
        return text.substring(lineBreak + 1)
    }

    /**
     * 节点作为重复家族成员的内容。
     *
     * 文本使用规范化形式，属性顺序和空白不影响比较。带子元素的元素合并时不会改写自身属性，
     * 所以把签名加自身属性作为 identity（例如 `<level id="1" type="Runner">`）；不带子元素的元素属性就是它的值，没有 identity。
     */
    private fun memberOf(node: XmlNode): FamilyDiff3.Member {
        var identity: String? = null
        if (node is XmlContainerNode) {
            identity = node.signature + node.attributes.toSortedMap()
        }
        return FamilyDiff3.Member(canonicalText(node), identity)
    }

    /**
     * 节点的规范化文本：签名、按名称排序的属性，以及子节点的规范化文本；叶子节点再加上文本内容
     */
    private fun canonicalText(node: XmlNode): String {
        val builder = StringBuilder(node.signature).append(node.attributes.toSortedMap())
        if (node is XmlContainerNode) {
            builder.append('{')
            for (child in node.children) {
                builder.append(canonicalText(child)).append(';')
            }
            builder.append('}')
        } else if (node is XmlLeafNode) {
            builder.append('"').append(node.text).append('"')
        }
        return builder.toString()
    }

    /**
     * 两个叶子节点的值是否相同：属性和文本内容都相同
     */
    private fun isSameLeafValue(first: XmlLeafNode, second: XmlLeafNode): Boolean {
        return first.attributes == second.attributes && first.text == second.text
    }

    /**
     * 节点的标签名，签名格式为 `element:标签名:...`
     */
    private fun tagNameOf(node: XmlNode): String {
        return node.signature.removePrefix("${TechlandXmlFileVisitor.ELEMENT}:").substringBefore(':')
    }

    private fun withoutWhitespace(text: String): String {
        return text.filterNot(Char::isWhitespace)
    }

    /**
     * 检查节点是否与原始基准MOD中的对应节点内容相同
     */
    private fun isNodeSameAsOriginalBaseMod(originalNode: XmlNode?, modNode: XmlNode): Boolean {
        // 如果没有原始基准MOD，则认为不相同
        if (vanillaRootNode == null) {
            return false
        }
        if (originalNode == null) {
            // 原始基准MOD中不存在这个节点
            return false
        }
        if (modNode is XmlLeafNode && originalNode is XmlLeafNode) {
            return isSameLeafValue(modNode, originalNode)
        }
        return modNode.attributes == originalNode.attributes
    }

    override fun countSyntaxErrors(content: String): Int {
        return countSyntaxErrorsWith(content, ::TechlandXMLLexer, ::TechlandXMLParser, { it.document() })
    }

    /**
     * 解析字符串内容为ParseResult
     */
    private fun parseContent(content: String): ParsedResult<XmlContainerNode> {
        return parseContentWithTemplate(
            content = content,
            lexerFactory = ::TechlandXMLLexer,
            parserFactory = ::TechlandXMLParser,
            parseTreeFactory = { it.document() },
            astBuilder = { tokenStream, parseTree ->
                val visitor = TechlandXmlFileVisitor(tokenStream)
                visitor.visitDocument(parseTree) as XmlContainerNode
            }
        )
    }
}
