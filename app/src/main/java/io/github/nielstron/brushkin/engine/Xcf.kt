package io.github.nielstron.brushkin.engine

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * GIMP's native XCF format.
 *
 * Reading supports versions 0–22: RGB / grayscale / indexed images, 8/16/32-bit integer and
 * 16/32/64-bit float precision (linear data is converted to sRGB), uncompressed, RLE and zlib tiles,
 * layer offsets, opacity, visibility, modes, lock alpha, layer masks and layer groups (as
 * Brushkin groups). Writing produces version 11 files (8-bit sRGB, zlib) with masks and groups, or
 * version 22 when a layer has effects GIMP can run. Pixels are never baked: effects stay live, as
 * GIMP layer effects (mapped to GIMP's own filters where it has them) and otherwise in a
 * "brushkin-effects" parasite.
 * Parasites also carry text layers and export metadata; GIMP keeps parasites it doesn't know.
 */
object Xcf {
    private const val PROP_END = 0
    private const val PROP_COLORMAP = 1
    private const val PROP_OPACITY = 6
    private const val PROP_MODE = 7
    private const val PROP_VISIBLE = 8
    private const val PROP_LINKED = 9
    private const val PROP_LOCK_POSITION = 32
    private const val PROP_LOCK_ALPHA = 10
    private const val PROP_APPLY_MASK = 11
    private const val PROP_ACTIVE_LAYER = 2
    private const val PROP_OFFSETS = 15
    private const val PROP_COMPRESSION = 17
    private const val PROP_GUIDES = 18
    private const val PROP_SELECTION = 4
    private const val PROP_COLOR = 16
    private const val PROP_GROUP_ITEM = 29
    private const val PROP_ITEM_PATH = 30
    private const val PROP_FLOAT_OPACITY = 33
    private const val PROP_LOCK_CONTENT = 28
    private const val PROP_PARASITES = 21
    private const val PROP_FILTER_REGION = 44
    private const val PROP_FILTER_ARGUMENT = 45
    private const val PROP_FILTER_CLIP = 46
    private const val MODE_REPLACE = 62
    private const val ARG_INT = 1
    private const val ARG_BOOL = 2
    private const val ARG_FLOAT = 3
    private const val ARG_ENUM = 5
    private const val ARG_CONFIG = 6
    private const val ARG_UINT = 7
    private const val ARG_COLOR = 8
    private const val EFFECTS_PARASITE = "brushkin-effects"
    private const val TEXT_PARASITE = "brushkin-text"
    private const val METADATA_PARASITE = "brushkin-export-metadata"
    /** GIMP refuses this as a live filter: its "transform" category is blocked. */
    private const val GIMP_HIDDEN = "gegl:polar-coordinates"
    /** GIMP discards a filter saved with another version; every other listed operation is 0:0. */
    private val GIMP_VERSIONS = mapOf("gegl:exposure" to "1:0")
    private const val GIMP_NON_LINEAR = 1f
    private const val COLOR_FORMAT = "R'G'B'A float"

    private class GimpArg(val name: String, val type: Int, val value: Float, val text: String = "", val color: Int = 0)
    private class GimpFilter(val operation: String, val args: List<GimpArg>)
    private fun floats(vararg args: Pair<String, Float>) = args.map { (k, v) -> GimpArg(k, ARG_FLOAT, v) }
    private fun named(e: LayerEffect, operation: String) = GeglOperations.properties(operation).map { it.getString("key") }.zip(e.params).toMap()
    private fun config(text: String) = listOf(GimpArg("config", ARG_CONFIG, 0f, "(time 0)\n$text"))
    private fun num(v: Float) = java.math.BigDecimal(v.toString()).toPlainString()
    /** GIMP's color adjustments keep every channel or hue range in one serialized "config" argument. */
    private fun levelsConfig(p: List<Float>) = "(trc non-linear)\n(clamp-input no)\n(clamp-output no)\n(channel value)\n(low-input ${num(p[0] / 255f)})\n(high-input ${num(p[1] / 255f)})\n(gamma ${num(p[2])})\n(low-output ${num(p[3] / 255f)})\n(high-output ${num(p[4] / 255f)})\n" +
        listOf("red", "green", "blue", "alpha").joinToString("") { "(channel $it)\n(low-input 0)\n(high-input 1)\n(gamma 1)\n(low-output 0)\n(high-output 1)\n" }
    private fun hueSaturationConfig(p: List<Float>) = "(range all)\n(hue ${num(p[0] / 180f)})\n(saturation ${num(p[1])})\n(lightness ${num(p[2])})\n" +
        listOf("red", "yellow", "green", "cyan", "blue", "magenta").joinToString("") { "(range $it)\n(hue 0)\n(saturation 0)\n(lightness 0)\n" } + "(overlap 0)\n"
    private fun colorBalanceConfig(p: List<Float>) = "(range shadows)\n(cyan-red 0)\n(magenta-green 0)\n(yellow-blue 0)\n(range midtones)\n(cyan-red ${num(p[0])})\n(magenta-green ${num(p[1])})\n(yellow-blue ${num(p[2])})\n(range highlights)\n(cyan-red 0)\n(magenta-green 0)\n(yellow-blue 0)\n(preserve-luminosity no)\n"
    /** A serialized config's numbers, by channel or range ("" before the first). */
    private fun configSections(text: String): Map<String, Map<String, Float>> {
        val sections = HashMap<String, HashMap<String, Float>>()
        var section = ""
        for (m in Regex("""\(([a-z-]+) ([^)\s]+)\)""").findAll(text)) {
            val (key, value) = m.destructured
            if (key == "channel" || key == "range") section = value else value.toFloatOrNull()?.let { sections.getOrPut(section) { HashMap() }[key] = it }
        }
        return sections
    }
    /** Whether the settings Brushkin can't hold ([others]) are all at their [defaults]. */
    private fun allDefault(sections: Map<String, Map<String, Float>>, others: List<String>, defaults: Map<String, Float>) =
        others.all { s -> sections[s].orEmpty().all { (k, v) -> v == (defaults[k] ?: return@all true) } }

    /** Undoes the float error of scaling to GIMP's units and back. */
    private fun tidy(v: Float) = (v * 1000f).roundToInt() / 1000f

    /** The filter GIMP runs for [e]: its own where it has one, or null if it has none. */
    private fun gimpFilter(e: LayerEffect): GimpFilter? {
        val p = e.params
        if (e.paramsVersion < 2) return when (e.name) {
            "Levels" -> GimpFilter("gimp:levels", listOf(GimpArg("trc", ARG_ENUM, GIMP_NON_LINEAR)) + config(levelsConfig(p)))
            "Brightness-Contrast" -> GimpFilter("gimp:brightness-contrast", config("(brightness ${num(p[0])})\n(contrast ${num(p[1])})\n"))
            "Hue-Saturation" -> GimpFilter("gimp:hue-saturation", config(hueSaturationConfig(p)))
            "Threshold" -> GimpFilter("gimp:threshold", floats("low" to p[0] / 255f, "high" to p[1] / 255f))
            "Posterize" -> GimpFilter("gimp:posterize", listOf(GimpArg("levels", ARG_INT, p[0])))
            else -> null
        }
        return when (e.name) {
            "Colorize" -> GimpFilter("gimp:colorize", floats("hue" to p[0] / 360f, "saturation" to p[1], "lightness" to p[2]))
            "Color Balance" -> GimpFilter("gimp:color-balance", config(colorBalanceConfig(p)))
            "Threshold" -> named(e, "gegl:threshold").let { GimpFilter("gimp:threshold", floats("low" to it.getValue("value"), "high" to it.getValue("high"))) }
            "Posterize" -> GimpFilter("gimp:posterize", listOf(GimpArg("levels", ARG_INT, named(e, "gegl:posterize").getValue("levels"))))
            else -> {
                val operation = GeglOperations.operation(e.name)?.takeIf { it != GIMP_HIDDEN } ?: return null
                GimpFilter(operation, GeglOperations.properties(operation).zip(e.params).map { (p, value) ->
                    GimpArg(p.getString("key"), when (p.getString("kind")) {
                        "double" -> ARG_FLOAT; "int" -> ARG_INT; "uint", "seed" -> ARG_UINT; "boolean" -> ARG_BOOL; else -> ARG_ENUM
                    }, value)
                } + e.colors.map { (key, color) -> GimpArg(key, ARG_COLOR, 0f, color = color) })
            }
        }
    }

    /** The effect for a filter in the file; null if Brushkin has no equivalent. */
    private fun brushkinEffect(operation: String, args: Map<String, Float>, configText: String, colors: Map<String, Int>, visible: Boolean): LayerEffect? {
        fun arg(key: String, default: Float) = args[key] ?: default
        fun gegl(title: String, op: String, values: Map<String, Float>) = LayerEffect(title,
            GeglOperations.properties(op).map { values[it.getString("key")] ?: it.getDouble("default").toFloat() }, visible = visible)
        return when (operation) {
            "gimp:threshold" -> if (arg("channel", 0f) != 0f) null else gegl("Threshold", "gegl:threshold", mapOf("value" to arg("low", 0.5f), "high" to arg("high", 1f)))
            "gimp:posterize" -> gegl("Posterize", "gegl:posterize", mapOf("levels" to arg("levels", 3f)))
            "gimp:colorize" -> LayerEffect("Colorize", listOf(tidy(arg("hue", 0.5f) * 360f), arg("saturation", 0.5f), arg("lightness", 0f)), visible = visible)
            "gimp:color-balance" -> {
                val c = configSections(configText)
                if (!allDefault(c, listOf("shadows", "highlights"), mapOf("cyan-red" to 0f, "magenta-green" to 0f, "yellow-blue" to 0f))) return null
                val m = c["midtones"].orEmpty()
                LayerEffect("Color Balance", listOf(m["cyan-red"] ?: 0f, m["magenta-green"] ?: 0f, m["yellow-blue"] ?: 0f), visible = visible)
            }
            "gimp:levels" -> {
                val c = configSections(configText)
                if (!allDefault(c, listOf("red", "green", "blue", "alpha"), mapOf("low-input" to 0f, "high-input" to 1f, "gamma" to 1f, "low-output" to 0f, "high-output" to 1f))) return null
                val v = c["value"].orEmpty()
                LayerEffect("Levels", listOf(tidy((v["low-input"] ?: 0f) * 255f), tidy((v["high-input"] ?: 1f) * 255f), v["gamma"] ?: 1f,
                    tidy((v["low-output"] ?: 0f) * 255f), tidy((v["high-output"] ?: 1f) * 255f)), visible = visible, paramsVersion = 1)
            }
            "gimp:brightness-contrast" -> configSections(configText)[""].orEmpty().let {
                LayerEffect("Brightness-Contrast", listOf(it["brightness"] ?: 0f, it["contrast"] ?: 0f), visible = visible, paramsVersion = 1)
            }
            "gimp:hue-saturation" -> {
                val c = configSections(configText)
                if (!allDefault(c, listOf("red", "yellow", "green", "cyan", "blue", "magenta"), mapOf("hue" to 0f, "saturation" to 0f, "lightness" to 0f))) return null
                val all = c["all"].orEmpty()
                LayerEffect("Hue-Saturation", listOf(tidy((all["hue"] ?: 0f) * 180f), all["saturation"] ?: 0f, all["lightness"] ?: 0f), visible = visible, paramsVersion = 1)
            }
            else -> GeglOperations.title(operation)?.let { title ->
                val known = GeglOperations.colorProperties(operation).map { it.getString("key") }
                gegl(title, operation, args).copy(colors = colors.filterKeys { it in known })
            }
        }
    }

    private class Reader(val b: ByteBuffer, val version: Int) {
        val wide = version >= 11
        fun u32(): Int = b.int
        fun ptr(): Long = if (wide) b.long else (b.int.toLong() and 0xFFFFFFFFL)
        fun str(): String {
            val n = u32()
            if (n == 0) return ""
            val bytes = ByteArray(n); b.get(bytes)
            return String(bytes, 0, (n - 1).coerceAtLeast(0), Charsets.UTF_8)
        }
        fun seek(p: Long) { b.position(p.toInt()) }
    }

    /** Bytes per channel + whether values are linear light + kind (0 int, 1 half, 2 float). */
    private class Precision(val bpc: Int, val linear: Boolean, val kind: Int)

    private fun precision(version: Int, p: Int): Precision = when {
        version < 4 -> Precision(1, false, 0)
        version == 4 -> when (p) { 0 -> Precision(1, false, 0); 1 -> Precision(2, false, 0); 2 -> Precision(4, false, 0); 3 -> Precision(2, true, 1); 4 -> Precision(4, true, 2); else -> error("Unknown precision $p") }
        version in 5..6 -> when (p) {
            100 -> Precision(1, true, 0); 150 -> Precision(1, false, 0); 200 -> Precision(2, true, 0); 250 -> Precision(2, false, 0)
            300 -> Precision(4, true, 0); 350 -> Precision(4, false, 0); 400 -> Precision(2, true, 1); 450 -> Precision(2, false, 1)
            500 -> Precision(4, true, 2); 550 -> Precision(4, false, 2); else -> error("Unknown precision $p")
        }
        else -> when (p) {
            100 -> Precision(1, true, 0); 150 -> Precision(1, false, 0); 200 -> Precision(2, true, 0); 250 -> Precision(2, false, 0)
            300 -> Precision(4, true, 0); 350 -> Precision(4, false, 0); 500 -> Precision(2, true, 1); 550 -> Precision(2, false, 1)
            600 -> Precision(4, true, 2); 650 -> Precision(4, false, 2)
            700 -> Precision(8, true, 3); 750 -> Precision(8, false, 3)
            else -> error("Unknown precision $p")
        }
    }

    private class XLayer(
        val name: String, val w: Int, val h: Int, val type: Int, var opacity: Float = 1f, var visible: Boolean = true,
        var mode: Int = 0, var ox: Int = 0, var oy: Int = 0, var lockAlpha: Boolean = false, var lockPixels: Boolean = false,
        var applyMask: Boolean = true, var linked: Boolean = false, var lockPosition: Boolean = false,
        var group: Boolean = false, var path: IntArray? = null, var hierarchy: Long = 0, var mask: Long = 0, var active: Boolean = false,
        var parasites: Map<String, String> = emptyMap(), var effects: List<LayerEffect> = emptyList(),
    )

    /** Brushkin's own parasites; other apps' may be binary. */
    private fun parasites(r: Reader, b: ByteBuffer, end: Int): Map<String, String> {
        val found = HashMap<String, String>()
        while (b.position() < end) {
            val name = r.str(); r.u32()
            val data = ByteArray(r.u32()); b.get(data)
            if (name.startsWith("brushkin-")) found[name] = String(data, Charsets.UTF_8)
        }
        return found
    }

    /** Null for a filter Brushkin doesn't have. */
    private fun readEffect(r: Reader, b: ByteBuffer, version: Int): LayerEffect? {
        r.str(); r.str()
        val operation = r.str()
        if (version >= 22) r.str()
        var visible = true
        val args = HashMap<String, Float>()
        var configText = ""
        val colors = HashMap<String, Int>()
        while (true) {
            val type = r.u32(); val len = r.u32()
            val start = b.position()
            when (type) {
                PROP_END -> break
                PROP_VISIBLE -> visible = r.u32() != 0
                PROP_FILTER_ARGUMENT -> {
                    val name = r.str()
                    when (r.u32()) {
                        ARG_INT, ARG_BOOL, ARG_ENUM -> args[name] = r.u32().toFloat()
                        ARG_UINT -> args[name] = (r.u32().toLong() and 0xFFFFFFFFL).toFloat()
                        ARG_FLOAT -> args[name] = b.float
                        ARG_CONFIG -> configText = r.str()
                        ARG_COLOR -> readColor(r, b)?.let { colors[name] = it }
                    }
                }
            }
            b.position(start + len)
        }
        return brushkinEffect(operation, args, configText, colors, visible)
    }

    /** GIMP's stored color: a babl format, its pixel bytes and a profile. Null for other formats. */
    private fun readColor(r: Reader, b: ByteBuffer): Int? {
        val format = r.str()
        val data = ByteArray(r.u32()); b.get(data)
        fun channel(v: Float) = ((if (v.isNaN()) 0f else v).coerceIn(0f, 1f) * 255f).roundToInt()
        val c = when {
            format == COLOR_FORMAT && data.size == 16 -> ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).let { p -> IntArray(4) { channel(p.float) } }
            format == "R'G'B'A u8" && data.size == 4 -> IntArray(4) { data[it].toInt() and 0xFF }
            else -> return null
        }
        return (c[3] shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]
    }

    /** Effects in the order they apply; ones only Brushkin runs go back where they were. */
    private fun allEffects(live: List<LayerEffect>, own: String?): List<LayerEffect> {
        val all = live.toMutableList()
        runCatching {
            val saved = org.json.JSONArray(own ?: return all)
            for (i in 0 until saved.length()) saved.getJSONObject(i).let {
                all.add(it.getInt("index").coerceAtMost(all.size), LayerEffect.fromJson(it.getJSONObject("effect")))
            }
        }
        return all
    }

    /** Whether [head] (the file's first bytes) is a GIMP XCF file. */
    fun looks(head: ByteArray) = head.size >= 9 && String(head, 0, 9, Charsets.US_ASCII) == "gimp xcf "

    fun read(bytes: ByteArray): Stack {
        val b = ByteBuffer.wrap(bytes) // big-endian
        val magic = String(bytes, 0, 9, Charsets.US_ASCII)
        require(magic == "gimp xcf ") { "Not a GIMP XCF file" }
        val ver = String(bytes, 9, 4, Charsets.US_ASCII)
        val version = if (ver == "file") 0 else ver.removePrefix("v").toIntOrNull() ?: error("Unknown XCF version $ver")
        b.position(14)
        val r = Reader(b, version)
        val w = r.u32(); val h = r.u32(); val base = r.u32()
        val prec = precision(version, if (version >= 4) r.u32() else 150)
        var compression = 0
        var colormap: IntArray? = null
        val guides = ArrayList<Guide>()
        var imageParasites = emptyMap<String, String>()
        // Image properties.
        while (true) {
            val type = r.u32(); val len = r.u32()
            val start = b.position()
            when (type) {
                PROP_END -> break
                PROP_PARASITES -> imageParasites = parasites(r, b, start + len)
                PROP_COMPRESSION -> compression = b.get().toInt()
                // Guides: (int32 position, int8 orientation: 1 horizontal, 2 vertical) each.
                PROP_GUIDES -> repeat(len / 5) { val pos = r.u32(); val o = b.get().toInt(); if (o == 1 || o == 2) guides.add(Guide(o == 2, pos)) }
                PROP_COLORMAP -> { val n = r.u32(); colormap = IntArray(n) { (0xFF shl 24) or ((b.get().toInt() and 0xFF) shl 16) or ((b.get().toInt() and 0xFF) shl 8) or (b.get().toInt() and 0xFF) } }
            }
            b.position(start + len)
        }
        // Value 3 ("fractal") is reserved in the format but no GIMP version ever wrote it.
        if (compression == 3) error("This XCF file uses an unknown compression")
        val layerPtrs = ArrayList<Long>()
        while (true) { val p = r.ptr(); if (p == 0L) break; layerPtrs.add(p) }
        val channelPtrs = ArrayList<Long>()
        while (true) { val p = r.ptr(); if (p == 0L) break; channelPtrs.add(p) }

        val xl = layerPtrs.map { p ->
            r.seek(p)
            val lw = r.u32(); val lh = r.u32(); val type = r.u32(); val name = r.str()
            val l = XLayer(name, lw, lh, type)
            while (true) {
                val t = r.u32(); val len = r.u32()
                val start = b.position()
                when (t) {
                    PROP_END -> break
                    PROP_OPACITY -> l.opacity = r.u32() / 255f
                    PROP_FLOAT_OPACITY -> l.opacity = b.float
                    PROP_VISIBLE -> l.visible = r.u32() != 0
                    PROP_MODE -> l.mode = r.u32()
                    PROP_OFFSETS -> { l.ox = r.u32(); l.oy = r.u32() }
                    PROP_LOCK_ALPHA -> l.lockAlpha = r.u32() != 0
                    PROP_LOCK_CONTENT -> l.lockPixels = r.u32() != 0
                    PROP_LINKED -> l.linked = r.u32() != 0
                    PROP_LOCK_POSITION -> l.lockPosition = r.u32() != 0
                    PROP_APPLY_MASK -> l.applyMask = r.u32() != 0
                    PROP_GROUP_ITEM -> l.group = true
                    PROP_ITEM_PATH -> l.path = IntArray(len / 4) { r.u32() }
                    PROP_ACTIVE_LAYER -> l.active = true
                    PROP_PARASITES -> l.parasites = parasites(r, b, start + len)
                }
                b.position(start + len)
            }
            l.hierarchy = r.ptr(); l.mask = r.ptr()
            val effectPtrs = ArrayList<Long>()
            if (version >= 20) while (true) { val e = r.ptr(); if (e == 0L) break; effectPtrs.add(e) }
            // GIMP lists the last-applied effect first.
            val live = effectPtrs.asReversed().mapNotNull { r.seek(it); readEffect(r, b, version) }
            l.effects = allEffects(live, l.parasites[EFFECTS_PARASITE])
            l
        }

        fun pixels(l: XLayer): Triple<TiledBitmap, Map<Long, Bitmap>, android.graphics.Rect?> {
            val px = readHierarchy(r, l.hierarchy, compression, prec, l.type, colormap, base)
            if (l.ox == 0 && l.oy == 0 && l.w == w && l.h == h) return Triple(TiledBitmap.fromPixels(px, w, h), emptyMap(), null)
            val t = Bitmap.createBitmap(l.w.coerceAtLeast(1), l.h.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                t.setPixels(px, 0, l.w, 0, 0, l.w, l.h)
                return LayerExtent.fromPlaced(t, l.ox, l.oy, w, h)
            } finally {
                t.recycle()
            }
        }

        val maskPrec = Precision(prec.bpc, linear = false, prec.kind)

        fun mask(l: XLayer): TiledBitmap? {
            if (l.mask == 0L) return null
            r.seek(l.mask)
            val mw = r.u32(); val mh = r.u32(); r.str()
            while (true) { val t = r.u32(); val len = r.u32(); if (t == PROP_END) break; b.position(b.position() + len) }
            val hier = r.ptr()
            val gray = readHierarchy(r, hier, compression, maskPrec, 2, null, 1) // grayscale channel
            for (i in gray.indices) gray[i] = gray[i] or 0xFF000000.toInt()
            if (l.ox == 0 && l.oy == 0 && mw == w && mh == h) return TiledBitmap.fromPixels(gray, w, h, fill = MASK_WHITE)
            val bmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
            try {
                bmp.setPixels(gray, 0, mw, 0, 0, mw, mh)
                return TiledBitmap.fromBitmap(bmp, w, h, l.ox, l.oy, fill = MASK_WHITE)
            } finally {
                bmp.recycle()
            }
        }

        // Build the tree. XCF lists items top-to-bottom; ITEM_PATH gives each item's position
        // (indices at each depth). Without paths everything is top level.
        fun toLayer(l: XLayer, children: List<Layer>?): Layer {
            val (px, outside, bounds) = if (l.group) Triple(TiledBitmap(w, h), emptyMap(), null) else pixels(l)
            val mode = modeOf(l.mode).let { if (it == LayerMode.PASS_THROUGH && !l.group) LayerMode.NORMAL else it }
            return Layer(
                name = l.name.ifEmpty { "Layer" },
                pixels = px, outside = outside, bounds = bounds,
                visible = l.visible, opacity = l.opacity.coerceIn(0f, 1f), mode = mode,
                lockAlpha = l.lockAlpha, lockPixels = l.lockPixels,
                lockPosition = l.lockPosition, linked = l.linked,
                mask = mask(l), maskEnabled = l.applyMask,
                effects = l.effects, text = l.parasites[TEXT_PARASITE]?.let { TextSpec.fromJson(it) },
                children = children,
            )
        }

        var topIndex = 0
        val paths = xl.map { l -> l.path?.toList() ?: listOf(topIndex++) }
        fun build(prefix: List<Int>): List<Layer> {
            val out = ArrayList<Layer>()
            for ((i, l) in xl.withIndex()) {
                val path = paths[i]
                if (path.size != prefix.size + 1 || path.subList(0, prefix.size) != prefix) continue
                out.add(toLayer(l, if (l.group) build(path) else null))
            }
            return out.asReversed() // bottom-most first
        }
        val tree = if (xl.any { it.path != null }) build(emptyList()) else xl.map { toLayer(it, if (it.group) emptyList() else null) }.asReversed()
        val layers = tree.ifEmpty { listOf(Layer(name = "Background", pixels = TiledBitmap(w, h))) }
        val activeIdx = xl.indexOfFirst { it.active }
        val activeName = if (activeIdx >= 0) xl[activeIdx].name else null
        val allLayers = flatten(layers)
        val active = allLayers.firstOrNull { it.name == activeName && it.children == null }
            ?: allLayers.lastOrNull { it.children == null }
            ?: layers.last()
        // Channels: saved selections, plus the selection itself (marked PROP_SELECTION).
        var selection: Selection? = null
        val channels = ArrayList<SavedChannel>()
        for (p in channelPtrs) runCatching {
            r.seek(p)
            val cw = r.u32(); val ch = r.u32(); val name = r.str()
            var opacity = 0.5f; var visible = false; var color = 0xFFE5484D.toInt(); var isSel = false
            while (true) {
                val t = r.u32(); val len = r.u32(); val start = b.position()
                when (t) {
                    PROP_END -> break
                    PROP_OPACITY -> opacity = (r.u32() / 255f).coerceIn(0f, 1f)
                    PROP_FLOAT_OPACITY -> opacity = b.float.coerceIn(0f, 1f)
                    PROP_VISIBLE -> visible = r.u32() != 0
                    PROP_SELECTION -> isSel = true
                    PROP_COLOR -> color = (0xFF shl 24) or ((b.get().toInt() and 0xFF) shl 16) or ((b.get().toInt() and 0xFF) shl 8) or (b.get().toInt() and 0xFF)
                }
                b.position(start + len)
            }
            if (cw != w || ch != h) return@runCatching
            val gray = readHierarchy(r, r.ptr(), compression, maskPrec, 2, null, 1)
            if (isSel) selection = Selection.fromBytes(ByteArray(gray.size) { (gray[it] and 0xFF).toByte() }, w, h)
            else channels.add(SavedChannel(name = name.ifEmpty { "Channel" }, mask = TiledBitmap.fromPixels(IntArray(gray.size) { (gray[it] and 0xFF) * 0x010101 or (0xFF shl 24) }, w, h, MASK_BLACK), color = color, opacity = opacity, visible = visible))
        }
        return Stack(w, h, layers, active.id, selection = selection, guides = guides, channels = channels,
            exportMetadata = imageParasites[METADATA_PARASITE]?.let { io.github.nielstron.brushkin.export.ExportMetadata.fromJson(it) } ?: io.github.nielstron.brushkin.export.ExportMetadata())
    }

    private fun flatten(l: List<Layer>): List<Layer> = l.flatMap { listOf(it) + flatten(it.children ?: emptyList()) }

    /** GIMP 2.10+/3 layer modes (and legacy ones) → Brushkin modes. */
    private fun modeOf(m: Int): LayerMode = when (m) {
        3, 30 -> LayerMode.MULTIPLY
        4, 31 -> LayerMode.SCREEN
        5, 23 -> LayerMode.OVERLAY
        6, 32 -> LayerMode.DIFFERENCE
        7, 33 -> LayerMode.ADDITION
        9, 35 -> LayerMode.DARKEN
        10, 36 -> LayerMode.LIGHTEN
        11, 24, 37 -> LayerMode.HUE
        12, 25, 38 -> LayerMode.SATURATION
        13, 26, 39 -> LayerMode.COLOR
        14, 27, 40, 56 -> LayerMode.LUMINOSITY
        16, 42 -> LayerMode.DODGE
        17, 43 -> LayerMode.BURN
        18, 44 -> LayerMode.HARD_LIGHT
        19, 45 -> LayerMode.SOFT_LIGHT
        52 -> LayerMode.EXCLUSION
        61 -> LayerMode.PASS_THROUGH
        else -> LayerMode.NORMAL
    }

    private fun xcfMode(m: LayerMode): Int = when (m) {
        LayerMode.NORMAL -> 28; LayerMode.MULTIPLY -> 30; LayerMode.SCREEN -> 31; LayerMode.OVERLAY -> 23
        LayerMode.DIFFERENCE -> 32; LayerMode.ADDITION -> 33; LayerMode.DARKEN -> 35; LayerMode.LIGHTEN -> 36
        LayerMode.HUE -> 37; LayerMode.SATURATION -> 38; LayerMode.COLOR -> 39; LayerMode.LUMINOSITY -> 56
        LayerMode.DODGE -> 42; LayerMode.BURN -> 43; LayerMode.HARD_LIGHT -> 44; LayerMode.SOFT_LIGHT -> 45
        LayerMode.EXCLUSION -> 52; LayerMode.PASS_THROUGH -> 61
    }

    /** Decode a hierarchy to ARGB ints. [type]: 0 RGB, 1 RGBA, 2 GRAY, 3 GRAYA, 4 INDEXED, 5 INDEXEDA. */
    private fun readHierarchy(r: Reader, ptr: Long, compression: Int, prec: Precision, type: Int, colormap: IntArray?, @Suppress("UNUSED_PARAMETER") base: Int): IntArray {
        r.seek(ptr)
        val w = r.u32(); val h = r.u32(); val bpp = r.u32()
        val levelPtr = r.ptr()
        r.seek(levelPtr)
        r.u32(); r.u32() // level width/height
        val channels = when (type) { 0 -> 3; 1 -> 4; 2 -> 1; 3 -> 2; 4 -> 1; 5 -> 2; else -> error("Unknown layer type $type") }
        val bpc = if (type >= 4) 1 else prec.bpc
        require(bpp == channels * bpc) { "Unexpected bytes per pixel $bpp" }
        val out = IntArray(w * h)
        val tilesX = (w + 63) / 64; val tilesY = (h + 63) / 64
        val ptrs = LongArray(tilesX * tilesY) { r.ptr() }
        val toSrgb = if (prec.linear) IntArray(256) { (255 * linToSrgb(it / 255f)).roundToInt() } else null
        val inflater = if (compression == 2) Inflater() else null
        val inflateBuf = if (compression == 2) ByteArray(64 * 64 * bpp) else null
        try {
        for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
            val tw = minOf(64, w - tx * 64); val th = minOf(64, h - ty * 64)
            val n = tw * th
            val curPtr = ptrs[ty * tilesX + tx]
            val next = if (ty * tilesX + tx + 1 < ptrs.size) ptrs[ty * tilesX + tx + 1] else -1L
            r.seek(curPtr)
            val data = when (compression) {
                0 -> ByteArray(n * bpp).also { r.b.get(it) }
                1 -> rle(r.b, n, bpp)
                2 -> {
                    val maxLen = if (next > curPtr) minOf(next - curPtr, r.b.remaining().toLong()).toInt() else r.b.remaining()
                    val inf = inflater!!
                    inf.reset()
                    val baseOff = r.b.arrayOffset() + r.b.position()
                    val step = 65_536
                    var fed = minOf(maxLen, step)
                    inf.setInput(r.b.array(), baseOff, fed)
                    val o = inflateBuf!!; val target = n * bpp
                    var off = 0
                    while (off < target && !inf.finished()) {
                        val read = inf.inflate(o, off, target - off)
                        off += read
                        if (read == 0) {
                            if (inf.needsInput() && fed < maxLen) {
                                val chunk = minOf(maxLen - fed, step)
                                inf.setInput(r.b.array(), baseOff + fed, chunk)
                                fed += chunk
                            } else break
                        }
                    }
                    if (off < target) o.fill(0, off, target)
                    o
                }
                else -> error("Unsupported compression $compression")
            }
            // Fast path for the common 8-bit sRGB RGB/RGBA case.
            if (bpc == 1 && !prec.linear && (type == 0 || type == 1)) {
                var idx = 0
                for (y in 0 until th) {
                    val row = (ty * 64 + y) * w + tx * 64
                    for (x in 0 until tw) {
                        val rr = data[idx].toInt() and 0xFF
                        val gg = data[idx + 1].toInt() and 0xFF
                        val bb = data[idx + 2].toInt() and 0xFF
                        val aa = if (type == 1) data[idx + 3].toInt() and 0xFF else 255
                        out[row + x] = (aa shl 24) or (rr shl 16) or (gg shl 8) or bb
                        idx += bpp
                    }
                }
                continue
            }
            // Pixels are interleaved, channels big-endian.
            for (i in 0 until n) {
                val px = tx * 64 + i % tw; val py = ty * 64 + i / tw
                fun ch(c: Int): Int {
                    val o = i * bpp + c * bpc
                    var v: Float = when {
                        bpc == 1 -> (data[o].toInt() and 0xFF) / 255f
                        prec.kind == 1 -> halfToFloat(((data[o].toInt() and 0xFF) shl 8) or (data[o + 1].toInt() and 0xFF))
                        bpc == 2 -> (((data[o].toInt() and 0xFF) shl 8) or (data[o + 1].toInt() and 0xFF)) / 65535f
                        prec.kind == 3 -> java.lang.Double.longBitsToDouble((0 until 8).fold(0L) { acc, k -> (acc shl 8) or (data[o + k].toLong() and 0xFF) }).toFloat()
                        prec.kind == 2 -> java.lang.Float.intBitsToFloat(((data[o].toInt() and 0xFF) shl 24) or ((data[o + 1].toInt() and 0xFF) shl 16) or ((data[o + 2].toInt() and 0xFF) shl 8) or (data[o + 3].toInt() and 0xFF))
                        else -> ((((data[o].toLong() and 0xFF) shl 24) or ((data[o + 1].toLong() and 0xFF) shl 16) or ((data[o + 2].toLong() and 0xFF) shl 8) or (data[o + 3].toLong() and 0xFF)) / 4294967295.0).toFloat()
                    }
                    if (v.isNaN()) v = 0f
                    v = v.coerceIn(0f, 1f)
                    return if (prec.linear && bpc > 1 && c < channels - (if (type == 1 || type == 3) 1 else 0)) (255 * linToSrgb(v)).roundToInt()
                    else (v * 255).roundToInt()
                }
                val argb = when (type) {
                    0, 1 -> {
                        var rr = ch(0); var gg = ch(1); var bb = ch(2)
                        if (toSrgb != null && bpc == 1) { rr = toSrgb[rr]; gg = toSrgb[gg]; bb = toSrgb[bb] }
                        ((if (type == 1) ch(3) else 255) shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                    2, 3 -> {
                        var g = ch(0)
                        if (toSrgb != null && bpc == 1) g = toSrgb[g]
                        ((if (type == 3) ch(1) else 255) shl 24) or (g shl 16) or (g shl 8) or g
                    }
                    else -> {
                        val idx = data[i * bpp].toInt() and 0xFF
                        val c = colormap?.getOrNull(idx) ?: 0xFF000000.toInt()
                        if (type == 5) ((data[i * bpp + 1].toInt() and 0xFF) shl 24) or (c and 0xFFFFFF) else c
                    }
                }
                out[py * w + px] = argb
            }
        }
        } finally {
            inflater?.end()
        }
        return out
    }

    private fun rle(b: ByteBuffer, n: Int, bpp: Int): ByteArray {
        // Each channel byte plane is RLE-encoded separately; output is interleaved.
        val out = ByteArray(n * bpp)
        for (c in 0 until bpp) {
            var i = 0
            while (i < n) {
                var p = b.get().toInt() and 0xFF
                if (p >= 128) {
                    val count = if (p == 128) (b.short.toInt() and 0xFFFF) else 256 - p
                    repeat(count) { out[(i++) * bpp + c] = b.get() }
                } else {
                    val count = if (p == 127) (b.short.toInt() and 0xFFFF) else p + 1
                    val v = b.get()
                    repeat(count) { out[(i++) * bpp + c] = v }
                    p = 0
                }
            }
        }
        return out
    }

    private fun linToSrgb(v: Float): Float = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f

    private fun halfToFloat(h: Int): Float {
        val s = (h shr 15) and 1; val e = (h shr 10) and 0x1F; val m = h and 0x3FF
        val v = when (e) { 0 -> m / 1024f * 2f.pow(-14); 31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN; else -> (1 + m / 1024f) * 2f.pow(e - 15) }
        return if (s == 1) -v else v
    }

    // ------------------------------------------------------------------ writing

    /** Writes an 8-bit sRGB zlib file: v011 for GIMP 2.10 and up, or v022 (GIMP 3) when it has live effects. */
    fun write(stack: Stack, os: OutputStream) {
        // Pointers are patched after the fact, so build into a growable byte buffer.
        val out = Bytes()
        val liveEffects = stack.all.any { l -> l.effects.any { gimpFilter(it) != null } }
        out.str(if (liveEffects) "gimp xcf v022" else "gimp xcf v011"); out.u8(0)
        out.u32(stack.width); out.u32(stack.height); out.u32(0); out.u32(150)
        out.prop(PROP_COMPRESSION) { u8(2) }
        if (stack.guides.isNotEmpty()) out.prop(PROP_GUIDES) { for (g in stack.guides) { u32(g.pos); u8(if (g.vertical) 2 else 1) } }
        out.prop(PROP_PARASITES) { parasite(METADATA_PARASITE, stack.exportMetadata.toJson()) }
        out.u32(PROP_END); out.u32(0)
        // Flatten the tree top-to-bottom with item paths.
        data class Item(val layer: Layer, val path: List<Int>)
        val items = ArrayList<Item>()
        fun walk(list: List<Layer>, prefix: List<Int>) {
            list.asReversed().forEachIndexed { i, l ->
                items.add(Item(l, prefix + i))
                l.children?.let { walk(it, prefix + i) }
            }
        }
        walk(stack.layers, emptyList())
        val layerPtrPos = IntArray(items.size)
        for (i in items.indices) { layerPtrPos[i] = out.size; out.u64(0) }
        out.u64(0) // end of layers
        // Saved channels, then the selection as GIMP's selection channel.
        val chanCount = stack.channels.size + (if (stack.selection != null) 1 else 0)
        val chanPtrPos = IntArray(chanCount)
        for (i in 0 until chanCount) { chanPtrPos[i] = out.size; out.u64(0) }
        out.u64(0) // end of channels
        if (liveEffects) out.u64(0) // end of paths (from v018)
        items.forEachIndexed { i, it ->
            out.patch64(layerPtrPos[i], out.size.toLong())
            writeLayer(out, it.layer, it.path, stack, it.layer.id == stack.activeId, liveEffects)
        }
        var chanIdx = 0
        for (c in stack.channels) {
            out.patch64(chanPtrPos[chanIdx++], out.size.toLong())
            out.u32(stack.width); out.u32(stack.height); out.xstr(c.name)
            out.prop(PROP_OPACITY) { u32((c.opacity * 255).roundToInt()) }
            out.prop(PROP_FLOAT_OPACITY) { f32(c.opacity) }
            out.prop(PROP_VISIBLE) { u32(if (c.visible) 1 else 0) }
            val col = c.color
            out.prop(PROP_COLOR) { u8((col shr 16) and 0xFF); u8((col shr 8) and 0xFF); u8(col and 0xFF) }
            out.u32(PROP_END); out.u32(0)
            val hp = out.size; out.u64(0)
            out.patch64(hp, out.size.toLong())
            writeHierarchy(out, c.mask.toPixels(), stack.width, stack.height, 1)
        }
        stack.selection?.let { sel ->
            out.patch64(chanPtrPos[chanIdx], out.size.toLong())
            out.u32(stack.width); out.u32(stack.height); out.xstr("Selection Mask")
            out.prop(PROP_OPACITY) { u32(128) }
            out.prop(PROP_FLOAT_OPACITY) { f32(0.5f) }
            out.prop(PROP_VISIBLE) { u32(0) }
            out.prop(PROP_COLOR) { u8(0); u8(0); u8(0) }
            out.prop(PROP_SELECTION) {}
            out.u32(PROP_END); out.u32(0)
            val hp = out.size; out.u64(0)
            out.patch64(hp, out.size.toLong())
            val bb = sel.bytes()
            writeHierarchy(out, IntArray(bb.size) { (bb[it].toInt() and 0xFF) * 0x010101 or (0xFF shl 24) }, stack.width, stack.height, 1)
        }
        out.writeTo(os)
    }

    private class Bytes {
        private var a = ByteArray(1 shl 16)
        var size = 0; private set
        private fun ensure(n: Int) { if (size + n > a.size) a = a.copyOf(maxOf(a.size * 2, size + n)) }
        fun u8(v: Int) { ensure(1); a[size++] = v.toByte() }
        fun u32(v: Int) { ensure(4); a[size++] = (v ushr 24).toByte(); a[size++] = (v ushr 16).toByte(); a[size++] = (v ushr 8).toByte(); a[size++] = v.toByte() }
        fun u64(v: Long) { u32((v ushr 32).toInt()); u32(v.toInt()) }
        fun f32(v: Float) = u32(java.lang.Float.floatToIntBits(v))
        fun bytes(b: ByteArray, off: Int = 0, len: Int = b.size - off) { ensure(len); System.arraycopy(b, off, a, size, len); size += len }
        fun str(s: String) { bytes(s.toByteArray(Charsets.US_ASCII)) }
        fun xstr(s: String) { val b = s.toByteArray(Charsets.UTF_8); u32(b.size + 1); bytes(b); u8(0) }
        fun patch64(pos: Int, v: Long) { for (k in 0 until 8) a[pos + k] = (v ushr (56 - 8 * k)).toByte() }
        fun prop(type: Int, body: Bytes.() -> Unit) {
            u32(type); val lenPos = size; u32(0); val start = size; body()
            val len = size - start
            a[lenPos] = (len ushr 24).toByte(); a[lenPos + 1] = (len ushr 16).toByte(); a[lenPos + 2] = (len ushr 8).toByte(); a[lenPos + 3] = len.toByte()
        }
        fun parasite(name: String, text: String) { xstr(name); u32(1); val b = text.toByteArray(Charsets.UTF_8); u32(b.size); bytes(b) } // 1: persistent
        fun writeTo(os: OutputStream) = os.write(a, 0, size)
    }

    private fun writeLayer(out: Bytes, l: Layer, path: List<Int>, s: Stack, active: Boolean, liveEffects: Boolean) {
        // Layers keep their own size and offset (smaller than the canvas, or reaching past it).
        val reg = if (l.children != null) android.graphics.Rect(0, 0, s.width, s.height) else LayerExtent.saveRegion(l, s.width, s.height)
        val lw = reg.width(); val lh = reg.height()
        out.u32(lw); out.u32(lh); out.u32(1); out.xstr(l.name)
        if (active) out.prop(PROP_ACTIVE_LAYER) {}
        out.prop(PROP_OPACITY) { u32((l.opacity * 255).roundToInt()) }
        out.prop(PROP_FLOAT_OPACITY) { f32(l.opacity) }
        out.prop(PROP_VISIBLE) { u32(if (l.visible) 1 else 0) }
        out.prop(PROP_LINKED) { u32(if (l.linked) 1 else 0) }
        if (l.lockPosition) out.prop(PROP_LOCK_POSITION) { u32(1) }
        if (l.lockPixels) out.prop(PROP_LOCK_CONTENT) { u32(1) }
        out.prop(PROP_LOCK_ALPHA) { u32(if (l.lockAlpha) 1 else 0) }
        out.prop(PROP_APPLY_MASK) { u32(if (l.maskEnabled) 1 else 0) }
        out.prop(PROP_OFFSETS) { u32(reg.left); u32(reg.top) }
        out.prop(PROP_MODE) { u32(xcfMode(l.mode)) }
        if (l.children != null) out.prop(PROP_GROUP_ITEM) {}
        if (path.size > 1) out.prop(PROP_ITEM_PATH) { path.forEach { u32(it) } }
        val live = l.effects.mapNotNull { e -> gimpFilter(e)?.let { e to it } }
        val own = org.json.JSONArray()
        l.effects.forEachIndexed { i, e -> if (gimpFilter(e) == null) own.put(org.json.JSONObject().put("index", i).put("effect", e.toJson())) }
        if (own.length() > 0 || l.text != null) out.prop(PROP_PARASITES) {
            if (own.length() > 0) parasite(EFFECTS_PARASITE, own.toString())
            l.text?.let { parasite(TEXT_PARASITE, it.toJson()) }
        }
        out.u32(PROP_END); out.u32(0)
        val hierPos = out.size; out.u64(0)
        val maskPos = out.size; out.u64(0)
        val effectPos = out.size
        if (liveEffects) repeat(live.size + 1) { out.u64(0) }
        out.patch64(hierPos, out.size.toLong())
        val px = if (l.children != null) null
            else if (reg == android.graphics.Rect(0, 0, s.width, s.height) && l.outside.isEmpty()) l.pixels.toPixels()
            else LayerExtent.render(l, reg).let { b ->
                try { IntArray(lw * lh).also { b.getPixels(it, 0, lw, 0, 0, lw, lh) } } finally { b.recycle() }
            }
        writeHierarchy(out, px, lw, lh, 4)
        // GIMP lists the last-applied effect first.
        live.asReversed().forEachIndexed { i, (e, filter) ->
            out.patch64(effectPos + 8 * i, out.size.toLong())
            writeEffect(out, e, filter)
        }
        val m = l.mask ?: return
        out.patch64(maskPos, out.size.toLong())
        out.u32(lw); out.u32(lh); out.xstr("${l.name} mask")
        out.prop(PROP_OPACITY) { u32(255) }
        out.prop(PROP_VISIBLE) { u32(0) }
        out.u32(PROP_END); out.u32(0)
        val mh = out.size; out.u64(0)
        out.patch64(mh, out.size.toLong())
        // The mask matches the layer's extent; beyond the canvas it's white (fully shown).
        val mpx = if (lw == s.width && lh == s.height && reg.left == 0 && reg.top == 0) m.toPixels() else {
            val mb = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888)
            try {
                mb.eraseColor(MASK_WHITE)
                val c = android.graphics.Canvas(mb); c.translate(-reg.left.toFloat(), -reg.top.toFloat()); Compositor.drawTiles(c, m, null, null)
                IntArray(lw * lh).also { mb.getPixels(it, 0, lw, 0, 0, lw, lh) }
            } finally {
                mb.recycle()
            }
        }
        writeHierarchy(out, mpx, lw, lh, 1)
    }

    private fun writeEffect(out: Bytes, e: LayerEffect, filter: GimpFilter) {
        out.xstr(""); out.xstr("gimp-image"); out.xstr(filter.operation); out.xstr(GIMP_VERSIONS[filter.operation] ?: "0:0")
        out.prop(PROP_VISIBLE) { u32(if (e.visible) 1 else 0) }
        out.prop(PROP_FLOAT_OPACITY) { f32(1f) }
        out.prop(PROP_MODE) { u32(MODE_REPLACE) }
        out.prop(PROP_FILTER_CLIP) { u32(0) }
        out.prop(PROP_FILTER_REGION) { u32(1) } // the whole layer
        for (a in filter.args) out.prop(PROP_FILTER_ARGUMENT) {
            xstr(a.name); u32(a.type)
            when (a.type) {
                ARG_FLOAT -> f32(a.value)
                ARG_BOOL -> u32(if (a.value != 0f) 1 else 0)
                ARG_CONFIG -> xstr(a.text)
                ARG_COLOR -> {
                    xstr(COLOR_FORMAT); u32(16)
                    for (shift in intArrayOf(16, 8, 0, 24)) u32(Integer.reverseBytes(java.lang.Float.floatToIntBits(((a.color ushr shift) and 0xFF) / 255f)))
                    u32(0) // no profile
                }
                ARG_UINT -> u32(a.value.toLong().toInt())
                else -> u32(a.value.toInt())
            }
        }
        out.u32(PROP_END); out.u32(0)
        out.u64(0) // no effect mask
    }

    private fun writeHierarchy(out: Bytes, px: IntArray?, w: Int, h: Int, bpp: Int) {
        out.u32(w); out.u32(h); out.u32(bpp)
        val levelPos = out.size; out.u64(0); out.u64(0)
        out.patch64(levelPos, out.size.toLong())
        out.u32(w); out.u32(h)
        val tilesX = (w + 63) / 64; val tilesY = (h + 63) / 64
        val tilePos = IntArray(tilesX * tilesY) { val p = out.size; out.u64(0); p }
        out.u64(0)
        val deflater = Deflater(6)
        val raw = ByteArray(64 * 64 * bpp)
        val chunk = ByteArray(64 * 64 * bpp + 64)
        try {
            for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
                val tw = minOf(64, w - tx * 64); val th = minOf(64, h - ty * 64)
                val o: Int
                if (px == null) {
                    o = tw * th * bpp
                    raw.fill(0, 0, o)
                } else {
                    var k = 0
                    for (y in 0 until th) for (x in 0 until tw) {
                        val c = px[(ty * 64 + y) * w + tx * 64 + x]
                        if (bpp == 4) { raw[k++] = (c shr 16).toByte(); raw[k++] = (c shr 8).toByte(); raw[k++] = c.toByte(); raw[k++] = (c ushr 24).toByte() }
                        else raw[k++] = luma(c).toByte()
                    }
                    o = k
                }
                deflater.reset(); deflater.setInput(raw, 0, o); deflater.finish()
                out.patch64(tilePos[ty * tilesX + tx], out.size.toLong())
                while (!deflater.finished()) {
                    val n = deflater.deflate(chunk)
                    if (n > 0) out.bytes(chunk, 0, n)
                }
            }
        } finally {
            deflater.end()
        }
    }
}
