package ankol.mod.merger.mergers.json

import ankol.mod.merger.antlr.json.JSONLexer
import ankol.mod.merger.antlr.json.JSONParser
import ankol.mod.merger.constants.UserChoice
import ankol.mod.merger.core.BaseTreeNode
import ankol.mod.merger.core.files.AbstractArchiveFile
import ankol.mod.merger.domain.MergeResult
import ankol.mod.merger.domain.MergeContext
import ankol.mod.merger.domain.ParsedResult
import ankol.mod.merger.exception.BusinessException
import ankol.mod.merger.mergers.AbstractFileMerger
import ankol.mod.merger.mergers.ConflictRecord
import ankol.mod.merger.mergers.json.node.JsonArrayNode
import ankol.mod.merger.mergers.json.node.JsonContainerNode
import ankol.mod.merger.mergers.json.node.JsonPairNode
import ankol.mod.merger.tools.logger
import org.antlr.v4.runtime.TokenStreamRewriter

/**
 * JSON文件合并器
 *
 * @author Ankol
 */
class TechlandJsonFileMerger(context: MergeContext) : AbstractFileMerger(context) {
    private val log = logger()

    /**
     * 冲突项列表
     */
    private val conflicts = ArrayList<ConflictRecord>()

    /**
     * 新增节点记录
     */
    private data class NewNodeRecord(
        val parentContainer: BaseTreeNode,
        val previousSibling: BaseTreeNode?,
        val newNode: BaseTreeNode
    )

    /**
     * 新增节点列表
     */
    private val newNodes = ArrayList<NewNodeRecord>()

    /**
     * 累积文件使用的换行符，新增节点的文本沿用它，避免在 CRLF 文件里混进单独的 LF
     */
    private var lineSeparator = "\n"

    /**
     * 原始基准MOD对应文件的语法树
     */
    private var vanillaRootNode: BaseTreeNode? = null

    override fun merge(accumulatedFile: AbstractArchiveFile, incomingModFile: AbstractArchiveFile): MergeResult {
        try {
            //解析基准文件
            val parsedResult = context.baseModManager.parseForm(accumulatedFile.fileEntryName) { parseContent(it) }
            if (parsedResult != null) {
                vanillaRootNode = parsedResult.astNode
            }
            val accumulatedContent = accumulatedFile.getContent()
            lineSeparator = if (accumulatedContent.contains("\r\n")) "\r\n" else "\n"
            val baseResult = parseContent(accumulatedContent)
            val modResult = parseContent(incomingModFile.getContent())
            val baseRoot = baseResult.astNode
            val modRoot = modResult.astNode

            deepCompare(vanillaRootNode, baseRoot, modRoot)
            //冲突解决
            if (context.isFirstMerge && conflicts.isNotEmpty()) {
                for (record in conflicts) {
                    // 普通修改冲突：使用MOD修改的版本
                    record.userChoice = UserChoice.MERGE_MOD
                }
            } else if (conflicts.isNotEmpty()) {
                context.conflictResolver.resolveConflict(conflicts)
            }
            return MergeResult(getMergedContent(baseResult), context.mergedHistory)
        } catch (e: Exception) {
            log.error("Error during JSON file merge: ${accumulatedFile.fileName} Reason: ${e.message}", e)
            throw BusinessException("文件${accumulatedFile.fileName}合并失败")
        } finally {
            // 清理状态，准备下一个文件合并
            conflicts.clear()
            newNodes.clear()
            vanillaRootNode = null
        }
    }

    private fun deepCompare(
        originalNode: BaseTreeNode?,
        baseNode: BaseTreeNode,
        modNode: BaseTreeNode
    ) {
        when (baseNode) {
            //对象节点
            is JsonContainerNode if modNode is JsonContainerNode -> {
                compareContainers(originalNode as? JsonContainerNode, baseNode, modNode)
            }
            //数组节点
            is JsonArrayNode if modNode is JsonArrayNode -> {
                compareArrays(originalNode as? JsonArrayNode, baseNode, modNode)
            }
            //叶子节点
            else -> {
                compareLeafNodes(originalNode, baseNode, modNode)
            }
        }
    }

    /**
     * 比较容器节点（JSON对象）
     */
    private fun compareContainers(
        originalContainer: JsonContainerNode?,
        baseContainer: JsonContainerNode,
        modContainer: JsonContainerNode
    ) {
        var previousSiblingInBase: BaseTreeNode? = null

        for ((signature, modChild) in modContainer.childrens) {
            val originalChild = originalContainer?.childrens?.get(signature)
            val baseChild = baseContainer.childrens[signature]

            //不存在，新增
            if (baseChild == null) {
                newNodes.add(NewNodeRecord(baseContainer, previousSiblingInBase, modChild))
            } else {
                previousSiblingInBase = baseChild

                if (modChild is JsonPairNode && baseChild is JsonPairNode) {
                    val modValue = modChild.value
                    val baseValue = baseChild.value

                    if (modValue != null && baseValue != null) {
                        when (baseValue) {
                            // 对象节点对比
                            is JsonContainerNode if modValue is JsonContainerNode -> {
                                deepCompare((originalChild as? JsonPairNode)?.value, baseValue, modValue)
                            }
                            // 数组节点对比
                            is JsonArrayNode if modValue is JsonArrayNode -> {
                                deepCompare((originalChild as? JsonPairNode)?.value, baseValue, modValue)
                            }
                            // 叶子节点，直接比较文本
                            else -> {
                                if (baseValue.sourceText != modValue.sourceText) {
                                    // 检查是否与原始基准MOD相同
                                    val originalValue = (originalChild as? JsonPairNode)?.value
                                    if (originalValue == null || originalValue.sourceText != modValue.sourceText) {
                                        if (originalValue != null && originalValue.sourceText == baseValue.sourceText) {
                                            // base与原版一致，mod做了修改，自动合并
                                            val record = ConflictRecord(
                                                context.currentFileName,
                                                context.accumulatedModName,
                                                context.mergeModName,
                                                baseChild.signature,
                                                baseChild,
                                                modChild
                                            )
                                            record.userChoice = UserChoice.MERGE_MOD
                                            conflicts.add(record)
                                        } else {
                                            // 发生冲突，记录完整的PairNode（包含key和value）
                                            conflicts.add(
                                                ConflictRecord(
                                                    context.currentFileName,
                                                    context.accumulatedModName,
                                                    context.mergeModName,
                                                    baseChild.signature,
                                                    baseChild,  // 完整的PairNode
                                                    modChild    // 完整的PairNode
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    deepCompare(originalChild, baseChild, modChild)
                }
            }
        }
    }

    /**
     * 比较数组节点
     */
    private fun compareArrays(
        originalArray: JsonArrayNode?,
        baseArray: JsonArrayNode,
        modArray: JsonArrayNode
    ) {
        val baseElements = baseArray.getElements()
        val modElements = modArray.getElements()

        // 简单策略：如果数组长度或内容不同，视为冲突
        if (baseElements.size != modElements.size) {
            if (!isNodeSameAsOriginalBaseMod(originalArray, modArray)) {
                conflicts.add(
                    ConflictRecord(
                        context.currentFileName,
                        context.accumulatedModName,
                        context.mergeModName,
                        baseArray.signature,
                        baseArray,
                        modArray
                    )
                )
            }
        } else {
            // 逐个比较数组元素
            for (i in baseElements.indices) {
                val originalElement = originalArray?.getElements()?.getOrNull(i)
                deepCompare(originalElement, baseElements[i], modElements[i])
            }
        }
    }

    /**
     * 比较叶子节点
     */
    private fun compareLeafNodes(
        originalNode: BaseTreeNode?,
        baseNode: BaseTreeNode,
        modNode: BaseTreeNode
    ) {
        val baseText = baseNode.sourceText
        val modText = modNode.sourceText

        if (baseText != modText) {
            // 不相同，检查是否跟基准mod的一样，不一样视为冲突
            if (!isNodeSameAsOriginalBaseMod(originalNode, modNode)) {
                conflicts.add(
                    ConflictRecord(
                        context.currentFileName,
                        context.accumulatedModName,
                        context.mergeModName,
                        baseNode.signature,
                        baseNode,
                        modNode
                    )
                )
            }
        }
    }

    /**
     * 检查节点是否与原始基准MOD相同
     */
    private fun isNodeSameAsOriginalBaseMod(originalNode: BaseTreeNode?, modNode: BaseTreeNode): Boolean {
        if (originalNode == null) {
            return false
        }
        return originalNode.sourceText == modNode.sourceText
    }

    /**
     * 获取合并后的内容
     */
    private fun getMergedContent(baseResult: ParsedResult<BaseTreeNode>): String {
        val rewriter = TokenStreamRewriter(baseResult.tokenStream)

        // 处理冲突节点
        for (conflictRecord in conflicts) {
            if (conflictRecord.userChoice == UserChoice.MERGE_MOD) {
                // 普通修改冲突：用户选择了 Mod
                val baseNode = conflictRecord.baseNode
                val modNode = conflictRecord.modNode
                rewriter.replace(baseNode.startTokenIndex, baseNode.stopTokenIndex, modNode.sourceText)
            }
        }

        // 处理新增节点：插在已有兄弟后面的逐个插入；插在开头的按容器分组，一次写入，保证逗号正确
        val leadingInserts = LinkedHashMap<BaseTreeNode, MutableList<BaseTreeNode>>()
        for (record in newNodes) {
            val previousSibling = record.previousSibling
            if (previousSibling != null) {
                val indent = leadingIndent(previousSibling) ?: (containerIndent(record.parentContainer) + INDENT_UNIT)
                rewriter.insertAfter(previousSibling.stopTokenIndex, ",$lineSeparator$indent${record.newNode.sourceText}")
            } else {
                leadingInserts.getOrPut(record.parentContainer) { mutableListOf() }.add(record.newNode)
            }
        }
        for ((container, inserted) in leadingInserts) {
            rewriter.insertAfter(container.startTokenIndex, buildLeadingInsertText(container, inserted))
        }

        return rewriter.text
    }

    /**
     * 构建插在容器开头的文本。
     *
     * 多个新节点之间用逗号分隔；容器里原本就有子节点时，最后一个新节点后面也要补逗号。
     * 缩进沿用容器第一个子节点的缩进，容器为空时用容器缩进加一级。
     *
     * @param container 父容器（对象或数组）
     * @param inserted 按顺序插入的新节点
     * @return 紧跟在左括号后面的插入文本
     */
    private fun buildLeadingInsertText(container: BaseTreeNode, inserted: List<BaseTreeNode>): String {
        val existingChildren = childrenOf(container)
        val firstChild = existingChildren.firstOrNull()
        val indent = firstChild?.let { child: BaseTreeNode -> leadingIndent(child) } ?: (containerIndent(container) + INDENT_UNIT)
        val text = inserted.joinToString(",") { node: BaseTreeNode -> "$lineSeparator$indent${node.sourceText}" }
        if (firstChild != null) {
            return "$text,"
        }
        return text + lineSeparator + containerIndent(container)
    }

    /**
     * 容器现有的子节点
     */
    private fun childrenOf(container: BaseTreeNode): List<BaseTreeNode> {
        return when (container) {
            is JsonContainerNode -> container.childrens.values.toList()
            is JsonArrayNode -> container.getElements()
            else -> emptyList()
        }
    }

    /**
     * 节点所在行的缩进。节点前面的隐藏空白里没有换行（与上一个节点同一行）时返回 null。
     *
     * @param node 节点
     * @return 缩进文本，或 null
     */
    private fun leadingIndent(node: BaseTreeNode): String? {
        val previous = node.startTokenIndex - 1
        if (previous < 0) {
            return null
        }
        val text = node.tokenStream.get(previous).text ?: return null
        val lineBreak = text.lastIndexOf('\n')
        if (lineBreak < 0 || text.isNotBlank()) {
            return null
        }
        return text.substring(lineBreak + 1)
    }

    /**
     * 容器自身所在行的缩进。容器是键值对的值时，取键值对的缩进。
     *
     * @param container 容器
     * @return 缩进文本，取不到时为空串
     */
    private fun containerIndent(container: BaseTreeNode): String {
        val tokens = container.tokenStream
        var index = container.startTokenIndex - 1
        while (index >= 0) {
            val text = tokens.get(index).text ?: return ""
            val lineBreak = text.lastIndexOf('\n')
            if (lineBreak >= 0) {
                val tail = text.substring(lineBreak + 1)
                return if (tail.isBlank()) tail else ""
            }
            index--
        }
        return ""
    }

    override fun countSyntaxErrors(content: String): Int {
        return countSyntaxErrorsWith(content, ::JSONLexer, ::JSONParser, { it.json() })
    }

    private fun parseContent(content: String): ParsedResult<BaseTreeNode> {
        return parseContentWithTemplate(
            content = content,
            lexerFactory = ::JSONLexer,
            parserFactory = ::JSONParser,
            parseTreeFactory = { it.json() },
            astBuilder = { tokenStream, parseTree ->
                // 使用Visitor转换为节点树
                val visitor = TechlandJsonFileVisitor(tokenStream)
                visitor.visit(parseTree)
            }
        )
    }

    companion object {
        /**
         * 取不到现有缩进时，每层缩进使用的空白
         */
        private const val INDENT_UNIT = "    "
    }
}
