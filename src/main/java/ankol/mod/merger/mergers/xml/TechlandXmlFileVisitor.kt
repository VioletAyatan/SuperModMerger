package ankol.mod.merger.mergers.xml

import ankol.mod.merger.antlr.xml.TechlandXMLLexer
import ankol.mod.merger.antlr.xml.TechlandXMLParser
import ankol.mod.merger.antlr.xml.TechlandXMLParser.DocumentContext
import ankol.mod.merger.antlr.xml.TechlandXMLParser.ElementContext
import ankol.mod.merger.antlr.xml.TechlandXMLParserBaseVisitor
import ankol.mod.merger.mergers.xml.node.XmlContainerNode
import ankol.mod.merger.mergers.xml.node.XmlLeafNode
import ankol.mod.merger.mergers.xml.node.XmlNode
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.TerminalNode

/**
 * XML文件访问器 - 用于从ANTLR解析树构建XML AST树
 *
 * @param tokenStream Token流引用（用于按需提取源文本）
 * @author Ankol
 */
class TechlandXmlFileVisitor(val tokenStream: CommonTokenStream) : TechlandXMLParserBaseVisitor<XmlNode>() {
    companion object {
        const val ELEMENT: String = "element"

        /**
         * 优先级属性名称列表 - 用于识别元素的主要标识符
         *
         * `n` 对应消光1的 `<prop n="名称" v="值"/>`，放在最后，不影响已有属性的优先级
         */
        private val PRIORITY_ATTRIBUTE_NAMES = arrayOf("id", "uid", "name", "key", "Name", "type", "property_id", "class", "n")
    }

    /**
     * 访问document - 创建根节点
     */
    override fun visitDocument(ctx: DocumentContext): XmlNode {
        val rootNode = XmlContainerNode(
            signature = "ROOT",
            startTokenIndex = getStartTokenIndex(ctx),
            stopTokenIndex = getStopTokenIndex(ctx),
            line = ctx.start.line,
            tokenStream = tokenStream,
            attributes = mutableMapOf()
        )

        for (eleCtx in ctx.element()) {
            rootNode.addChild(buildElement(eleCtx))
        }
        return rootNode
    }

    /**
     * 访问element - 创建element节点
     */
    override fun visitElement(ctx: ElementContext): XmlNode {
        return buildElement(ctx)
    }

    /**
     * 获取context的起始token索引
     */
    private fun getStartTokenIndex(ctx: ParserRuleContext): Int {
        return ctx.start.tokenIndex
    }

    /**
     * 获取context的结束token索引
     */
    private fun getStopTokenIndex(ctx: ParserRuleContext): Int {
        return ctx.stop.tokenIndex
    }

    /**
     * 从属性列表中提取识别属性：按 [PRIORITY_ATTRIBUTE_NAMES] 的顺序取第一个存在的属性
     *
     * 没有这些属性时返回 null：其余属性多半是会被 MOD 修改的值，不能放进签名，
     * 这类元素的签名只有标签名，签名相同的兄弟交给重复家族按内容和位置对齐。
     *
     * @param attributes 元素的属性
     * @return `属性名=属性值`，没有识别属性时为 null
     */
    private fun extractIdentifyingAttribute(attributes: List<TechlandXMLParser.AttributeContext>): String? {
        for (priorityName in PRIORITY_ATTRIBUTE_NAMES) {
            for (attr in attributes) {
                val attrName = attr.Name().text
                if (priorityName == attrName) {
                    return "$attrName=${normalizeValue(attr.STRING().text)}"
                }
            }
        }
        return null
    }

    /**
     * 构建元素签名：`element:标签名:识别属性`，没有识别属性时为 `element:标签名`
     *
     * 签名不包含兄弟下标：插入或删除一个兄弟元素后，后面元素的签名不能跟着变。
     *
     * @param tagName 标签名
     * @param identifyingAttr 识别属性，没有时为 null
     * @return 签名
     */
    private fun buildSignature(tagName: String, identifyingAttr: String?): String {
        if (identifyingAttr.isNullOrEmpty()) {
            return "$ELEMENT:$tagName"
        }
        return "$ELEMENT:$tagName:$identifyingAttr"
    }

    /**
     * 把一个元素转成节点，子元素递归处理
     *
     * @param ctx 元素
     * @return 有子元素时为容器节点，否则为叶子节点
     */
    private fun buildElement(ctx: ElementContext): XmlNode {
        val tagName: String = ctx.Name().first().text
        val attributes = ctx.attribute()

        var identifyingAttr: String? = null
        val cleanAttributes: MutableMap<String, String> = LinkedHashMap()
        if (attributes != null) {
            for (attrCtx in ctx.attribute()) {
                val attrKey = attrCtx.Name().text
                val attrValue = attrCtx.STRING().text // 这里拿到的是带引号的原文，如 "  5  "
                // 清洗值：去掉引号，去掉首尾空格
                val cleanValue = normalizeValue(attrValue)
                cleanAttributes[attrKey] = cleanValue
            }
            identifyingAttr = extractIdentifyingAttribute(attributes)
        }

        val signature = buildSignature(tagName, identifyingAttr)
        val content = ctx.content()

        // 判断是否为容器节点（有子元素）
        if (content != null && content.element().isNotEmpty()) {
            val containerNode = XmlContainerNode(
                signature = signature,
                startTokenIndex = getStartTokenIndex(ctx),
                stopTokenIndex = getStopTokenIndex(ctx),
                line = ctx.start.line,
                tokenStream = tokenStream,
                attributes = cleanAttributes
            )

            // 添加子元素
            for (childCtx in content.element()) {
                containerNode.addChild(buildElement(childCtx))
            }
            return containerNode
        } else {
            // 叶子节点（没有子元素或为自闭合标签）
            return XmlLeafNode(
                signature = signature,
                startTokenIndex = getStartTokenIndex(ctx),
                stopTokenIndex = getStopTokenIndex(ctx),
                line = ctx.start.line,
                tokenStream = tokenStream,
                attributes = cleanAttributes,
                text = leafTextOf(content)
            )
        }
    }

    /**
     * 叶子元素的文本内容：去掉注释和处理指令后首尾去空白
     *
     * @param content 元素内容，自闭合元素为 null
     * @return 文本内容，没有时为空字符串
     */
    private fun leafTextOf(content: TechlandXMLParser.ContentContext?): String {
        if (content == null || content.childCount == 0) {
            return ""
        }
        val builder = StringBuilder()
        for (index in 0 until content.childCount) {
            val child = content.getChild(index)
            if (child is TerminalNode && (child.symbol.type == TechlandXMLLexer.COMMENT || child.symbol.type == TechlandXMLLexer.PI)) {
                continue
            }
            builder.append(child.text)
        }
        return builder.toString().trim()
    }

    /**
     * 标准化文本
     */
    private fun normalizeValue(raw: String?): String {
        if (raw == null) return ""
        var value = raw.trim()
        // 去掉首尾引号
        if (value.length >= 2) {
            val first = value[0]
            val last = value[value.length - 1]
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                value = value.substring(1, value.length - 1)
            }
        }
        // 再次去空格 (应对 id="  Value  " 的情况)
        return value.trim()
    }
}
