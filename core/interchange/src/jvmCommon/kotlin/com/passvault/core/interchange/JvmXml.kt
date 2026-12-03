package com.passvault.core.interchange

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal actual fun xmlTree(text: String): XmlNode {
    val stack = ArrayDeque<XmlNode>()
    var total = 0
    val document = XmlNode("", emptyMap())
    stack.add(document)
    val parser = SAXParserFactory.newInstance().newSAXParser().xmlReader
    parser.setFeature("http://xml.org/sax/features/external-general-entities", false)
    parser.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    parser.contentHandler = object : DefaultHandler() {
        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            require(stack.size <= 64 && ++total <= 100_000 && attributes.length <= 256)
            val node = XmlNode(qName, (0 until attributes.length).associate {
                attributes.getQName(it) to attributes.getValue(it)
            })
            stack.last().children.add(node)
            stack.addLast(node)
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            val buffer = stack.last().text
            require(buffer.length + length <= 1_048_576)
            buffer.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            stack.removeLast()
        }
    }
    parser.parse(InputSource(StringReader(text)))
    return document.children.single()
}
