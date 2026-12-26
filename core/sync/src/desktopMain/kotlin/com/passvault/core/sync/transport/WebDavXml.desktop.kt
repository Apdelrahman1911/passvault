package com.passvault.core.sync.transport

import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

internal fun parseWebDavHrefs(xml: ByteArray): List<String> {
    val text = xml.decodeToString(throwOnInvalidSequence = true)
    require('\u0000' !in text && !text.contains("<!DOCTYPE", ignoreCase = true))
    require(!text.contains("<!ENTITY", ignoreCase = true))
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
