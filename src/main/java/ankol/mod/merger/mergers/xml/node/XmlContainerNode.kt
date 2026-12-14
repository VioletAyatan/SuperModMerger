package ankol.mod.merger.mergers.xml.node

import org.antlr.v4.runtime.CommonTokenStream

/**
 * XML容器节点，标识可以有子节点的容器
 * 例如：<skills> ... </skills>
 *
 * @author Ankol
 */
class XmlContainerNode(
    signature: String,
    startTokenIndex: Int,
    stopTokenIndex: Int,
    line: Int,
    tokenStream: CommonTokenStream,
    attributes: MutableMap<String, String>
) : XmlNode(signature, startTokenIndex, stopTokenIndex, line, tokenStream, attributes) {
    /**
     * 子节点，按源文件顺序排列。签名相同的兄弟节点（例如消光1 default_levels.xml 中的 30 个 `<level id="1">`）都会保留
     */
    val children: MutableList<XmlNode> = ArrayList()

    /**
     * 添加子节点
     */
    fun addChild(node: XmlNode) {
        children.add(node)
    }

    override fun printTree(indent: String) {
        super.printTree(indent)
        for (child in children) {
            child.printTree("$indent  ")
        }
    }
}
