package io.github.nielstron.brushkin

/**
 * The readable part of a native crash's tombstone, in the layout of Android's text tombstones:
 * the signal, abort message and cause, and the crashing thread's backtrace.
 *
 * The tombstone is a protobuf (AOSP system/core/debuggerd/proto/tombstone.proto); this reads just
 * the fields used here, so no protobuf library is needed.
 */
internal object Tombstone {
    /** Frames beyond this are left to tombstone.pb. */
    private const val FRAMES = 40

    fun excerpt(bytes: ByteArray): String {
        val top = fields(bytes)
        val tid = top.varint(6)
        val out = StringBuilder()
        top.message(10)?.let { s ->
            val signal = fields(s)
            out.append("signal ${signal.varint(1)} (${signal.string(2)}), code ${signal.varint(3).toInt()} (${signal.string(4)})")
            out.appendLine(if (signal.varint(8) != 0L) ", fault addr 0x%x".format(signal.varint(9)) else ", fault addr --------")
        }
        top.string(14).takeIf { it.isNotEmpty() }?.let { out.appendLine("Abort message: '$it'") }
        for (cause in top.all(15)) out.appendLine("Cause: ${fields(cause as ByteArray).string(1)}")
        val thread = top.all(16).map { fields(fields(it as ByteArray).message(2)!!) }.firstOrNull { it.varint(1) == tid }
        if (thread == null) { out.appendLine("(no backtrace for the crashing thread $tid)"); return out.toString() }
        out.appendLine("backtrace (thread ${thread.string(2)}, tid $tid):")
        val frames = thread.all(4)
        frames.take(FRAMES).forEachIndexed { i, raw ->
            val f = fields(raw as ByteArray)
            out.append("  #%02d pc %016x  %s".format(i, f.varint(1), f.string(6).ifEmpty { "<unknown>" }))
            f.string(4).takeIf { it.isNotEmpty() }?.let { out.append(" ($it+${f.varint(5)})") }
            f.string(8).takeIf { it.isNotEmpty() }?.let { out.append(" (BuildId: $it)") }
            out.appendLine()
        }
        if (frames.size > FRAMES) out.appendLine("  … ${frames.size - FRAMES} more frames in tombstone.pb")
        return out.toString()
    }

    /** A message's fields by number: Long for varint and fixed values, ByteArray for length-delimited ones. */
    private class Fields(val values: Map<Int, List<Any>>) {
        fun all(n: Int): List<Any> = values[n].orEmpty()
        fun varint(n: Int) = all(n).lastOrNull() as Long? ?: 0L
        fun message(n: Int) = all(n).lastOrNull() as ByteArray?
        fun string(n: Int) = message(n)?.decodeToString() ?: ""
    }

    private fun fields(b: ByteArray): Fields {
        val values = HashMap<Int, MutableList<Any>>()
        var p = 0
        fun varint(): Long {
            var result = 0L; var shift = 0
            while (true) {
                val byte = b[p++].toInt()
                result = result or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
            }
        }
        fun fixed(size: Int): Long { var v = 0L; for (i in 0 until size) v = v or ((b[p + i].toLong() and 0xff) shl (8 * i)); p += size; return v }
        while (p < b.size) {
            val key = varint()
            val value: Any = when (val type = (key and 7).toInt()) {
                0 -> varint()
                1 -> fixed(8)
                2 -> { val n = varint().toInt(); b.copyOfRange(p, p + n).also { p += n } }
                5 -> fixed(4)
                else -> error("Unsupported protobuf wire type $type")
            }
            values.getOrPut((key ushr 3).toInt()) { mutableListOf() }.add(value)
        }
        return Fields(values)
    }
}
