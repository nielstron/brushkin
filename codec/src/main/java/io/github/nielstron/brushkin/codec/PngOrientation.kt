package io.github.nielstron.brushkin.codec

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.io.ByteArrayOutputStream
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** ImageMagick's textual raw profile has a type line, a decimal length and hexadecimal data. */
internal fun readPngRawExif(text: String): ByteArray {
    val lines = text.trim().lineSequence().iterator()
    require(lines.hasNext() && lines.next().trim().equals("exif", ignoreCase = true))
    require(lines.hasNext())
    val length = lines.next().trim().toInt()
    val hex = lines.asSequence().joinToString("").filterNot(Char::isWhitespace)
    require(hex.length % 2 == 0 && length == hex.length / 2)
    return hex.hexToByteArray()
}

private const val TIFF_NS = "http://ns.adobe.com/tiff/1.0/"
private const val RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"

/** The TIFF property of the primary RDF description can be either an attribute or an element. */
private class XmpTiffOrientation(val document: Document, val properties: List<Node>)

private fun parseXmpOrientation(packet: ByteArray): XmpTiffOrientation? {
    val text = packet.toString(Charsets.UTF_8)
    if (!text.contains("Orientation") || !text.contains(TIFF_NS) || text.contains("<!DOCTYPE")) return null
    val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
    val document = try {
        parser.parse(InputSource(StringReader(text)))
    } catch (_: SAXException) {
        return null // Optional XMP from another producer may be incomplete. Preserve its bytes.
    }
    val root = document.documentElement ?: return null
    val rdf = if (root.namespaceURI == RDF_NS && root.localName == "RDF") root else {
        if (root.namespaceURI != "adobe:ns:meta/") return null
        (0 until root.childNodes.length).map { root.childNodes.item(it) }
            .firstOrNull { it.namespaceURI == RDF_NS && it.localName == "RDF" } ?: return null
    }
    val properties = buildList<Node> {
        for (i in 0 until rdf.childNodes.length) {
            val description = rdf.childNodes.item(i) as? Element ?: continue
            if (description.namespaceURI != RDF_NS || description.localName != "Description") continue
            // An empty subject denotes the resource carrying this packet. Other descriptions
            // may identify a referenced image or a thumbnail with its own orientation.
            if (description.getAttributeNS(RDF_NS, "about").isNotEmpty() ||
                description.hasAttributeNS(RDF_NS, "ID") || description.hasAttributeNS(RDF_NS, "nodeID")) continue
            description.getAttributeNodeNS(TIFF_NS, "Orientation")?.let(::add)
            var child = description.firstChild
            while (child != null) {
                if (child.namespaceURI == TIFF_NS && child.localName == "Orientation") add(child)
                child = child.nextSibling
            }
        }
    }
    return if (properties.isEmpty()) null else XmpTiffOrientation(document, properties)
}

internal fun pngXmpOrientation(packet: ByteArray): Int? =
    parseXmpOrientation(packet)?.properties?.firstNotNullOfOrNull { node ->
        node.textContent.trim().toIntOrNull()?.takeIf { it in 1..8 }
    }

/** The packet with its TIFF orientation reset to 1. Exported pixels are already upright; keeping the old XMP rotation would rotate them again. */
fun normalizedXmpOrientation(packet: ByteArray): ByteArray {
    val parsed = parseXmpOrientation(packet) ?: return packet
    if (parsed.properties.none { (it.textContent.trim().toIntOrNull() ?: 0) in 2..8 }) return packet
    parsed.properties.forEach { it.textContent = "1" }
    val out = ByteArrayOutputStream(packet.size)
    TransformerFactory.newInstance().newTransformer().apply {
        setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    }.transform(DOMSource(parsed.document), StreamResult(out))
    return out.toByteArray()
}
