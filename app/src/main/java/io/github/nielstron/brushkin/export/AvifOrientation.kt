package io.github.nielstron.brushkin.export

import java.nio.ByteBuffer

private data class ItemBox(val type: String, val payload: Int, val end: Int)

private fun ByteBuffer.boxes(start: Int, end: Int): Sequence<ItemBox> = sequence {
    var offset = start
    while (offset <= end - 8) {
        val size32 = getInt(offset).toLong() and 0xFFFFFFFFL
        val header = if (size32 == 1L) 16 else 8
        if (offset > end - header) break
        val size = when (size32) {
            0L -> (end - offset).toLong()
            1L -> getLong(offset + 8)
            else -> size32
        }
        if (size < header || size > end - offset) break
        val type = String(array(), offset + 4, 4, Charsets.US_ASCII)
        val next = offset + size.toInt()
        yield(ItemBox(type, offset + header, next))
        offset = next
    }
}

internal fun isAvif(data: ByteArray): Boolean {
    // ftyp must identify the file as AVIF; HEIC can share the general "mif1" brand.
    if (data.size < 16) return false
    val bytes = ByteBuffer.wrap(data)
    if (bytes.getInt(4) != 0x66747970) return false // ftyp
    val ftyp = bytes.boxes(0, data.size).firstOrNull() ?: return false
    if (ftyp.end - ftyp.payload < 8) return false
    fun hasBrand(offset: Int): Boolean = when (bytes.getInt(offset)) {
        0x61766966, 0x61766973 -> true // avif, avis
        else -> false
    }
    if (hasBrand(ftyp.payload)) return true
    return (ftyp.payload + 8..ftyp.end - 4 step 4).any(::hasBrand)
}

private fun ByteBuffer.u8(offset: Int): Int = get(offset).toInt() and 0xFF
private fun ByteBuffer.u16(offset: Int): Int = getShort(offset).toInt() and 0xFFFF

internal data class AvifProperties(val orientation: Int = 1, val icc: ByteArray? = null)

/** Read the primary item's display properties. The auxiliary alpha or a thumbnail can have its own properties. */
internal fun avifProperties(data: ByteArray): AvifProperties {
    val bytes = ByteBuffer.wrap(data)
    // Keep the running transform as a counterclockwise rotation, followed by a left-right mirror.
    var turns = 0
    var mirrored = false
    var profile: ItemBox? = null
    for (box in bytes.primaryProperties()) {
        when (box.type) {
            "irot" -> {
                val angle = bytes.u8(box.payload) and 3
                turns = (turns + if (mirrored) -angle else angle) and 3
            }
            "imir" -> {
                // Axis 0 exchanges top and bottom, axis 1 exchanges left and right.
                if (bytes.u8(box.payload) and 1 == 0) turns = (turns + 2) and 3
                mirrored = !mirrored
            }
            "colr" -> profile = box
        }
    }
    val exif = if (mirrored) intArrayOf(2, 7, 4, 5) else intArrayOf(1, 8, 3, 6)
    // Copy only the associated profile, even if other items carry large or different profiles.
    val icc = profile?.let { box ->
        val start = box.payload + 4 // skip the colour_type
        val length = bytes.getInt(start)
        if (length in 128..box.end - start) data.copyOfRange(start, start + length) else null
    }
    return AvifProperties(exif[turns], icc)
}

private fun ByteBuffer.primaryProperties(): List<ItemBox> {
    val meta = boxes(0, limit()).firstOrNull { it.type == "meta" } ?: return emptyList()
    if (meta.end - meta.payload < 4) return emptyList()
    var primaryId: Int? = null
    var iprp: ItemBox? = null
    for (box in boxes(meta.payload + 4, meta.end)) {
        when (box.type) {
            "pitm" -> {
                val size = box.end - box.payload
                if (size >= 6 && u8(box.payload) == 0) primaryId = u16(box.payload + 4)
                else if (size >= 8) primaryId = getInt(box.payload + 4)
            }
            "iprp" -> iprp = box
        }
    }
    val primary = primaryId ?: return emptyList()
    val propertyBox = iprp ?: return emptyList()
    val indexed = mutableMapOf<Int, ItemBox>()
    val associations = mutableListOf<ItemBox>()
    for (box in boxes(propertyBox.payload, propertyBox.end)) {
        when (box.type) {
            "ipco" -> {
                // Property indices are one-based and at most fifteen bits wide.
                boxes(box.payload, box.end).take(0x7FFF).forEachIndexed { index, item ->
                    if (isDisplayProperty(item)) indexed[index + 1] = item
                }
            }
            "ipma" -> associations.add(box)
        }
    }
    if (indexed.isEmpty()) return emptyList()
    val result = mutableListOf<ItemBox>()
    for (ipma in associations) {
        if (ipma.end - ipma.payload < 8) continue
        val idBytes = if (u8(ipma.payload) == 0) 2 else 4
        val wide = u8(ipma.payload + 3) and 1 != 0
        var offset = ipma.payload + 8
        val entries = getInt(ipma.payload + 4).toLong() and 0xFFFFFFFFL
        if (entries > (ipma.end - offset) / (idBytes + 1)) continue
        repeat(entries.toInt()) {
            if (offset > ipma.end - idBytes - 1) return emptyList()
            val id = if (idBytes == 2) u16(offset) else getInt(offset)
            val count = u8(offset + idBytes)
            offset += idBytes + 1
            val size = count * if (wide) 2 else 1
            if (size > ipma.end - offset) return emptyList()
            if (id == primary) {
                repeat(count) { i ->
                    val index = if (wide) u16(offset + 2 * i) and 0x7FFF else u8(offset + i) and 0x7F
                    indexed[index]?.let { result.add(it) }
                }
            }
            offset += size
        }
    }
    return result
}

private fun ByteBuffer.isDisplayProperty(box: ItemBox): Boolean = when (box.type) {
    "irot", "imir" -> box.end > box.payload
    "colr" -> box.end - box.payload >= 8 && when (getInt(box.payload)) {
        0x70726F66, 0x72494343 -> true // prof, rICC
        else -> false // nclx carries numeric color descriptions, separate from ICC.
    }
    else -> false
}
