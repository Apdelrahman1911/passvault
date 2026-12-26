package com.passvault.core.sync.transport

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

internal fun parseWebDavHrefs(xml: ByteArray): List<String> {
    val text = xml.decodeToString(throwOnInvalidSequence = true)
    require('\u0000' !in text && !text.contains("<!DOCTYPE", ignoreCase = true))
    require(!text.contains("<!ENTITY", ignoreCase = true))
    val pullParser = createAndroidWebDavPullParser()
    return if (pullParser != null) {
        parseHrefsWithPullParser(pullParser, text)
    } else {
        parseHrefsWithHardenedDom(xml)
    }
}

@Suppress("TooGenericExceptionCaught") // Android host unit tests stub XmlPullParserFactory with RuntimeException.
private fun createAndroidWebDavPullParser(): XmlPullParser? = try {
    XmlPullParserFactory.newInstance().apply {
        isNamespaceAware = true
        isValidating = false
    }.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    }
} catch (_: Exception) {
    null
}

private fun parseHrefsWithPullParser(parser: XmlPullParser, text: String): List<String> {
    val hrefs = mutableListOf<String>()
    var totalElements = 0
    parser.setInput(StringReader(text))
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> {
                require(parser.depth <= 64 && ++totalElements <= 100_000)
                if (parser.namespace == "DAV:" && parser.name == "href") {
                    hrefs.add(parser.nextText().orEmpty())
                }
            }
            XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> {
                throw IllegalArgumentException("DOCTYPE and entity declarations are forbidden")
            }
        }
        event = parser.next()
    }
    return hrefs
}

private fun parseHrefsWithHardenedDom(xml: ByteArray): List<String> {
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isXIncludeAware = false
        isExpandEntityReferences = false
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
    }
    val doc = factory.newDocumentBuilder().parse(xml.inputStream())
    val hrefs = doc.getElementsByTagNameNS("DAV:", "href")
    return (0 until hrefs.length).map { hrefs.item(it).textContent.orEmpty() }
}
