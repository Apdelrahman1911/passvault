package com.passvault.core.interchange

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

internal actual fun xmlTree(text: String): XmlNode {
    require('\u0000' !in text && !text.contains("<!DOCTYPE", ignoreCase = true))
    require(!text.contains("<!ENTITY", ignoreCase = true))
    val stack = ArrayDeque<XmlNode>()
    var total = 0
    val document = XmlNode("", emptyMap())
    stack.add(document)
    val factory = SAXParserFactory.newInstance().apply {
        isXIncludeAware = false
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
    }
    val saxParser = factory.newSAXParser()
    runCatching { saxParser.setProperty("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
    runCatching { saxParser.setProperty("http://javax.xml.XMLConstants/property/accessExternalSchema", "") }
    val parser = saxParser.xmlReader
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
