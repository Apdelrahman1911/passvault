@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.passvault.core.interchange

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSXMLParser
import platform.Foundation.NSXMLParserDelegateProtocol
import platform.Foundation.create
import platform.darwin.NSObject

private class XmlDelegate : NSObject(), NSXMLParserDelegateProtocol {
    val document = XmlNode("", emptyMap())
    var decodingFailed = false
    private val stack = ArrayDeque(listOf(document))
    private var total = 0

    override fun parser(parser: NSXMLParser, didStartElement: String, namespaceURI: String?,
        qualifiedName: String?, attributes: Map<Any?, *>) {
        if (stack.size > 64 || ++total > 100_000 || attributes.size > 256) {
            parser.abortParsing()
        } else {
            val node = XmlNode(didStartElement, attributes.entries.associate { it.key as String to it.value as String })
            stack.last().children.add(node)
            stack.addLast(node)
        }
    }

    @kotlinx.cinterop.ObjCSignatureOverride
    override fun parser(parser: NSXMLParser, didEndElement: String, namespaceURI: String?, qualifiedName: String?) {
        stack.removeLast()
    }

    override fun parser(parser: NSXMLParser, foundCharacters: String) {
        val text = stack.last().text
        if (text.length + foundCharacters.length > 1_048_576) parser.abortParsing() else text.append(foundCharacters)
    }

    override fun parser(parser: NSXMLParser, foundCDATA: NSData) {
        if (stack.last().text.length.toULong() + foundCDATA.length > 1_048_576uL) {
            decodingFailed = true
            parser.abortParsing()
            return
        }
        val bytes = foundCDATA.toBytes()
        val decoded = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            decodingFailed = true
            parser.abortParsing()
            return
        }
        parser(parser, foundCharacters = decoded)
    }

    override fun parser(parser: NSXMLParser, foundInternalEntityDeclarationWithName: String, value: String?) {
        decodingFailed = true
        parser.abortParsing()
    }

    @kotlinx.cinterop.ObjCSignatureOverride
    override fun parser(
        parser: NSXMLParser,
        foundExternalEntityDeclarationWithName: String,
        publicID: String?,
        systemID: String?,
    ) {
        decodingFailed = true
        parser.abortParsing()
    }
}

internal actual fun xmlTree(text: String): XmlNode {
    val bytes = text.encodeToByteArray()
    require(bytes.isNotEmpty())
    val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
    val parser = NSXMLParser(data)
    val delegate = XmlDelegate()
    parser.delegate = delegate
    parser.shouldResolveExternalEntities = false
    require(parser.parse() && !delegate.decodingFailed)
    return delegate.document.children.single()
}

private fun NSData.toBytes() = ByteArray(length.toInt()).also { result ->
    if (result.isNotEmpty()) result.usePinned { platform.posix.memcpy(it.addressOf(0), bytes, length) }
}
