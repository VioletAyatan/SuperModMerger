package ankol.mod.merger.mergers.xml.node

import org.antlr.v4.runtime.CommonTokenStream

/**
 * XML叶子节点
 *
 * @author Ankol
 */
class XmlLeafNode(
    signature: String,
    startTokenIndex: Int,
    stopTokenIndex: Int,
    line: Int,
    tokenStream: CommonTokenStream,
    attributes: MutableMap<String, String>,
    /**
     * 文本内容（例如 `<default>English</default>` 中的 `English`），去掉了注释和首尾空白，没有时为空字符串
     */
    val text: String = "",
) : XmlNode(signature, startTokenIndex, stopTokenIndex, line, tokenStream, attributes)

