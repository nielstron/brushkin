package io.github.nielstron.brushkin.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * OpenRaster (.ora) — a zip of PNG layers plus stack.xml. It's the layered format GIMP, Krita and
 * MyPaint all read and write, so projects move freely between Brushkin and desktop GIMP.
 */
object Ora {
    fun write(stack: Stack, out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            // The mimetype entry must come first and be stored uncompressed.
            val mime = "image/openraster".toByteArray()
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED; size = mime.size.toLong(); compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zip.write(mime); zip.closeEntry()

            val xml = StringBuilder()
            xml.append("<?xml version='1.0' encoding='UTF-8'?>\n")
            // Guides as "v120 h80 …" in an extension attribute other apps ignore.
            val guides = if (stack.guides.isEmpty()) "" else " brushkin-guides=\"${stack.guides.joinToString(" ") { (if (it.vertical) "v" else "h") + it.pos }}\""
            xml.append("<image version=\"0.0.5\" w=\"${stack.width}\" h=\"${stack.height}\"$guides>\n<stack>\n")
            var n = 0
            fun writePngEntry(entryName: String, bmp: Bitmap) {
                zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                try {
                    zip.putNextEntry(ZipEntry(entryName))
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, zip)
                    zip.closeEntry()
                } finally {
                    zip.setLevel(java.util.zip.Deflater.DEFAULT_COMPRESSION)
                }
            }
            // stack.xml lists items top-most first; groups are nested <stack> elements.
            fun emit(list: List<Layer>) {
                for (l in list.asReversed()) {
                    val common = "name=\"${esc(l.name)}\" opacity=\"${l.opacity}\" visibility=\"${if (l.visible) "visible" else "hidden"}\" composite-op=\"${l.mode.oraName}\"" +
                        (if (l.id == stack.activeId) " selected=\"true\"" else "")
                    if (l.isGroup) {
                        val gm = l.mask
                        val gMaskIndex = if (gm != null) n++ else -1
                        xml.append("<stack $common isolation=\"${if (l.mode == LayerMode.PASS_THROUGH) "auto" else "isolate"}\"")
                        if (l.lockPosition) xml.append(" brushkin-lock-position=\"true\"")
                        if (l.linked) xml.append(" brushkin-linked=\"true\"")
                        if (gm != null) xml.append(" brushkin-mask=\"data/group${gMaskIndex}_mask.png\" brushkin-mask-enabled=\"${l.maskEnabled}\"")
                        xml.append(">\n")
                        if (gm != null) {
                            val mb = gm.toBitmap()
                            try { writePngEntry("data/group${gMaskIndex}_mask.png", mb) } finally { mb.recycle() }
                        }
                        emit(l.children!!)
                        xml.append("</stack>\n")
                        continue
                    }
                    val i = n++
                    val src = "data/layer$i.png"
                    // Layers keep their own extent: a smaller boundary, or content past the canvas.
                    val reg = LayerExtent.saveRegion(l, stack.width, stack.height)
                    val whole = reg == android.graphics.Rect(0, 0, stack.width, stack.height) && l.outside.isEmpty()
                    xml.append("<layer $common src=\"$src\" x=\"${reg.left}\" y=\"${reg.top}\"")
                    if (l.lockPosition) xml.append(" brushkin-lock-position=\"true\"")
                    if (l.lockPixels) xml.append(" brushkin-lock-pixels=\"true\"")
                    if (l.linked) xml.append(" brushkin-linked=\"true\"")
                    if (l.lockAlpha) xml.append(" alpha-preserve=\"true\"")
                    l.text?.let { xml.append(" brushkin-text=\"${esc(it.toJson())}\"") }
                    // Masks aren't part of the OpenRaster spec; other apps ignore these attributes.
                    val m = l.mask
                    if (m != null) xml.append(" brushkin-mask=\"data/layer${i}_mask.png\" brushkin-mask-enabled=\"${l.maskEnabled}\"")
                    if (l.effects.isEmpty()) xml.append("/>\n") else {
                        xml.append(">\n")
                        l.effects.asReversed().forEach { xml.append(filterXml(it)) } // top-most (last applied) first, like layers
                        xml.append("</layer>\n")
                    }
                    val lb = if (whole) l.pixels.toBitmap() else LayerExtent.render(l, reg)
                    try { writePngEntry(src, lb) } finally { lb.recycle() }
                    if (m != null) {
                        val mb = m.toBitmap()
                        try { writePngEntry("data/layer${i}_mask.png", mb) } finally { mb.recycle() }
                    }
                }
            }
            emit(stack.layers)
            xml.append("</stack>\n")
            // Saved channels (an extension other OpenRaster apps skip).
            for ((k, ch) in stack.channels.withIndex()) {
                val src = "data/channel$k.png"
                val colorHex = "#%08X".format(java.util.Locale.ROOT, ch.color)
                xml.append("<brushkin-channel name=\"${esc(ch.name)}\" src=\"$src\" color=\"$colorHex\" opacity=\"${ch.opacity}\" visible=\"${ch.visible}\"/>\n")
                val cb = ch.mask.toBitmap()
                try { writePngEntry(src, cb) } finally { cb.recycle() }
            }
            xml.append("</image>\n")
            zip.putNextEntry(ZipEntry("stack.xml")); zip.write(xml.toString().toByteArray()); zip.closeEntry()

            zip.putNextEntry(ZipEntry("brushkin/export-metadata.json")); zip.write(stack.exportMetadata.toJson().toByteArray()); zip.closeEntry()

            val merged = Compositor.flatten(stack)
            try {
                writePngEntry("mergedimage.png", merged)
                val ts = minOf(256f / stack.width, 256f / stack.height, 1f)
                val thumb = Bitmap.createScaledBitmap(merged, (stack.width * ts).toInt().coerceAtLeast(1), (stack.height * ts).toInt().coerceAtLeast(1), true)
                try {
                    writePngEntry("Thumbnails/thumbnail.png", thumb)
                } finally {
                    if (thumb !== merged) thumb.recycle()
                }
            } finally {
                merged.recycle()
            }
        }
    }

    /**
     * Whether [head] (the file's first bytes) is an OpenRaster file: a zip whose first entry is
     * "mimetype", stored uncompressed, holding "image/openraster" (as the format requires).
     */
    fun looks(head: ByteArray): Boolean {
        if (head.size < 54 || head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) return false
        val nameLength = (head[26].toInt() and 0xFF) or ((head[27].toInt() and 0xFF) shl 8)
        val extraLength = (head[28].toInt() and 0xFF) or ((head[29].toInt() and 0xFF) shl 8)
        val content = 30 + nameLength + extraLength
        return nameLength == 8 && String(head, 30, 8, Charsets.US_ASCII) == "mimetype" &&
            content + 16 <= head.size && String(head, content, 16, Charsets.US_ASCII) == "image/openraster"
    }

    fun read(input: InputStream): Stack {
        val files = HashMap<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (!e.isDirectory && e.name != "mergedimage.png" && !e.name.startsWith("Thumbnails/")) {
                    files[e.name] = zip.readBytes()
                }
            }
        }
        val xml = files["stack.xml"] ?: error("Not an OpenRaster file")
        val parser = Xml.newPullParser()
        parser.setInput(xml.inputStream(), "UTF-8")
        var w = 0; var h = 0
        val guides = ArrayList<Guide>()
        val channels = ArrayList<SavedChannel>()
        var activeId = -1L
        val opts = BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        // Each open <stack> collects its items (top-most first, as in the file).
        val open = ArrayList<Pair<Map<String, String>, ArrayList<Layer>>>()
        var root: ArrayList<Layer>? = null
        // The layer whose <filter> children are being read, and the filter under way.
        var layer: Layer? = null
        var filterAttrs: Map<String, String>? = null
        val filterParams = ArrayList<Pair<String, String>>()
        fun attrs(): Map<String, String> = (0 until parser.attributeCount).associate { parser.getAttributeName(it) to parser.getAttributeValue(it) }
        fun common(a: Map<String, String>) = Triple(a["visibility"] != "hidden", a["opacity"]?.toFloatOrNull() ?: 1f, LayerMode.fromOra(a["composite-op"]))
        fun decodeMask(a: Map<String, String>): TiledBitmap? = a["brushkin-mask"]?.let { files.remove(it) }
            ?.let { BitmapFactory.decodeByteArray(it, 0, it.size, opts) }
            // Masks are stored canvas-sized at the origin, whatever the layer's extent.
            ?.let { mb -> try { TiledBitmap.fromBitmap(mb, w, h, 0, 0, fill = MASK_WHITE) } finally { mb.recycle() } }
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "filter" -> if (layer != null) { filterAttrs = attrs(); filterParams.clear() }
                    "param" -> if (filterAttrs != null) { val name = attrs()["name"]; val value = parser.nextText(); if (name != null) filterParams.add(name to value) }
                    "brushkin-channel" -> {
                        val a = attrs()
                        val bytes = a["src"]?.let { files.remove(it) } ?: continue
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: continue
                        val mask = try { TiledBitmap.fromBitmap(bmp, w, h, fill = MASK_BLACK) } finally { bmp.recycle() }
                        channels.add(SavedChannel(name = a["name"] ?: "Channel", mask = mask,
                            color = a["color"]?.removePrefix("#")?.toLongOrNull(16)?.toInt() ?: 0xFFE5484D.toInt(),
                            opacity = a["opacity"]?.toFloatOrNull() ?: 0.5f, visible = a["visible"] == "true"))
                    }
                    "image" -> {
                        w = parser.getAttributeValue(null, "w").toInt(); h = parser.getAttributeValue(null, "h").toInt()
                        parser.getAttributeValue(null, "brushkin-guides")?.split(" ")?.forEach { t ->
                            t.drop(1).toIntOrNull()?.let { pos -> if (t[0] == 'v' || t[0] == 'h') guides.add(Guide(t[0] == 'v', pos)) }
                        }
                    }
                    "stack" -> open.add(attrs() to ArrayList())
                    "layer" -> {
                        val a = attrs()
                        val src = a["src"] ?: continue
                        val bytes = files.remove(src) ?: continue
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: continue
                        val x = a["x"]?.toFloatOrNull()?.toInt() ?: 0
                        val y = a["y"]?.toFloatOrNull()?.toInt() ?: 0
                        val (vis, op, mode) = common(a)
                        val (px, outside, bounds) = try { LayerExtent.fromPlaced(bmp, x, y, w, h) } finally { bmp.recycle() }
                        val l = Layer(
                            name = a["name"] ?: "Layer",
                            pixels = px, outside = outside, bounds = bounds,
                            lockPosition = a["brushkin-lock-position"] == "true",
                            lockPixels = a["brushkin-lock-pixels"] == "true",
                            linked = a["brushkin-linked"] == "true",
                            effects = a["brushkin-effects"]?.let { runCatching { LayerEffect.listFromJson(it) }.getOrNull() } ?: emptyList(),
                            visible = vis, opacity = op, mode = mode,
                            lockAlpha = a["alpha-preserve"] == "true",
                            mask = decodeMask(a),
                            maskEnabled = a["brushkin-mask-enabled"] != "false",
                            text = a["brushkin-text"]?.let { TextSpec.fromJson(it) },
                        )
                        if (a["selected"] == "true") activeId = l.id
                        open.lastOrNull()?.second?.add(l)
                        layer = l
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "layer") layer = null
                else if (parser.name == "filter" && filterAttrs != null) {
                    val a = filterAttrs!!; filterAttrs = null
                    val effect = a["type"]?.takeIf { it.startsWith("application:") }
                        ?.let { EffectState(it.removePrefix("application:"), filterParams.toList(), a["visibility"] != "hidden").toEffect() }
                    val items = open.lastOrNull()?.second
                    if (effect != null && items != null && layer != null) {
                        // Listed top-most first; effects are kept in the order they apply.
                        val updated = layer!!.copy(effects = listOf(effect) + layer!!.effects)
                        items[items.size - 1] = updated; layer = updated
                    }
                } else if (parser.name == "stack") {
                    val (a, items) = open.removeAt(open.size - 1)
                    val children = items.asReversed().toList() // bottom-most first
                    if (open.isEmpty()) root = ArrayList(children)
                    else {
                        val (vis, op, mode) = common(a)
                        val g = Layer(
                            name = a["name"] ?: "Layer Group", pixels = TiledBitmap(w, h),
                            visible = vis, opacity = op, mode = if (a["isolation"] == "auto") LayerMode.PASS_THROUGH else mode,
                            children = children,
                            lockPosition = a["brushkin-lock-position"] == "true",
                            linked = a["brushkin-linked"] == "true",
                            mask = decodeMask(a),
                            maskEnabled = a["brushkin-mask-enabled"] != "false",
                        )
                        if (a["selected"] == "true") activeId = g.id
                        open.last().second.add(g)
                    }
                }
            }
        }
        val layers = root ?: ArrayList()
        if (w <= 0 || h <= 0) error("Invalid image size")
        if (layers.isEmpty()) layers.add(Layer(name = "Background", pixels = TiledBitmap(w, h)))
        val st = Stack(w, h, layers, activeId, guides = guides, channels = channels,
            exportMetadata = files["brushkin/export-metadata.json"]?.let { io.github.nielstron.brushkin.export.ExportMetadata.fromJson(it.toString(Charsets.UTF_8)) } ?: io.github.nielstron.brushkin.export.ExportMetadata())
        return if (st.find(activeId) != null) st else st.copy(activeId = (st.all.lastOrNull { !it.isGroup } ?: st.all.last()).id)
    }

    /**
     * The syntax of OpenRaster's draft filter extension, inside the layer it applies to: other
     * apps then skip it and show the layer's own pixels. Krita's loader would fail on a filter
     * directly in a stack whose type isn't one of Krita's.
     */
    private fun filterXml(e: LayerEffect): String {
        val state = EffectState.of(e)
        val params = state.params.joinToString("") { (k, v) -> "<param name=\"${esc(k)}\">${esc(v)}</param>" }
        return "<filter name=\"${esc(state.type.substringAfter(':'))}\" type=\"application:${esc(state.type)}\" visibility=\"${if (state.visible) "visible" else "hidden"}\"><params>$params</params></filter>\n"
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    fun encode(bmp: Bitmap, format: String, quality: Int = 92, lossless: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        when (format) {
            "jpg" -> {
                // JPEG has no alpha; composite over white first.
                val flat = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(bmp, 0f, 0f, null) }
                flat.compress(Bitmap.CompressFormat.JPEG, quality, out)
                flat.recycle()
            }
            "webp" -> {
                // Android 10 uses quality 100 for lossless WebP; the named format arrived in 11.
                @Suppress("DEPRECATION")
                val webp = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    if (lossless) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
                } else Bitmap.CompressFormat.WEBP
                bmp.compress(webp, if (lossless) 100 else quality.coerceAtMost(99), out)
            }
            else -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return out.toByteArray()
    }
}
