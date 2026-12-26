package com.passvault.core.interchange

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

internal actual fun xmlTree(text: String): XmlNode {
    require('\u0000' !in text && !text.contains("<!DOCTYPE", ignoreCase = true))
    require(!text.contains("<!ENTITY", ignoreCase = true))
    val pullParser = createAndroidPullParser()
    return if (pullParser != null) {
        parseWithPullParser(pullParser, text)
    } else {
        parseWithHardenedSax(text)
    }
}

@Suppress("TooGenericExceptionCaught") // Android host unit tests stub XmlPullParserFactory with RuntimeException.
private fun createAndroidPullParser(): XmlPullParser? = try {
    XmlPullParserFactory.newInstance().apply {
        isNamespaceAware = false
        isValidating = false
    }.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    }
} catch (_: Exception) {
    null
}

private fun parseWithPullParser(parser: XmlPullParser, text: String): XmlNode {
    val stack = ArrayDeque<XmlNode>()
    var total = 0
    val document = XmlNode("", emptyMap())
    stack.add(document)
    parser.setInput(StringReader(text))
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> {
                val attrCount = parser.attributeCount
                require(stack.size <= 64 && ++total <= 100_000 && attrCount <= 256)
                val attrs = (0 until attrCount).associate {
                    parser.getAttributeName(it) to parser.getAttributeValue(it)
                }
                val node = XmlNode(parser.name, attrs)
                stack.last().children.add(node)
                stack.addLast(node)
            }
            XmlPullParser.TEXT -> {
                val chunk = parser.text.orEmpty()
                if (chunk.isNotEmpty()) {
                    val buffer = stack.last().text
                    require(buffer.length + chunk.length <= 1_048_576)
                    buffer.append(chunk)
                }
            }
            XmlPullParser.END_TAG -> {
                require(stack.size > 1)
                stack.removeLast()
            }
            XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> {
                throw IllegalArgumentException("DOCTYPE and entity declarations are forbidden")
            }
        }
        event = parser.next()
    }
    require(stack.size == 1)
    return document.children.single()
}

private fun parseWithHardenedSax(text: String): XmlNode {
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
