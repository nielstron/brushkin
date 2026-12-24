package io.github.nielstron.brushkin

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class TombstoneTest {
    private class Msg {
        val out = ByteArrayOutputStream()
        private fun raw(v: Long) { var x = v; while (x and 0x7fL.inv() != 0L) { out.write(((x and 0x7f) or 0x80).toInt()); x = x ushr 7 }; out.write(x.toInt()) }
        fun int(n: Int, v: Long) = apply { raw((n shl 3).toLong()); raw(v) }
        fun bytes(n: Int, b: ByteArray) = apply { raw((n shl 3 or 2).toLong()); raw(b.size.toLong()); out.write(b) }
        fun str(n: Int, s: String) = bytes(n, s.toByteArray())
        fun msg(n: Int, m: Msg) = bytes(n, m.out.toByteArray())
        fun fixed64(n: Int, v: Long) = apply { raw((n shl 3 or 1).toLong()); for (i in 0 until 8) out.write((v ushr (8 * i)).toInt() and 0xff) }
    }

    private fun frame(pc: Long, file: String, function: String = "", offset: Long = 0, buildId: String = "") =
        Msg().int(1, pc).int(2, pc + 0x7000_0000_0000).str(4, function).int(5, offset).str(6, file).str(8, buildId)

    private fun thread(id: Int, name: String, vararg frames: Msg) =
        Msg().int(1, id.toLong()).str(2, name).msg(3, Msg().str(1, "x0").int(2, 1)).apply { frames.forEach { msg(4, it) } }

    @Test fun excerptShowsSignalCauseAndTheCrashingThreadsBacktrace() {
        val tombstone = Msg()
            .int(1, 1).str(2, "vivo/PD2405/fingerprint").int(5, 100).int(6, 102)
            .msg(10, Msg().int(1, 11).str(2, "SIGSEGV").int(3, 1).str(4, "SEGV_MAPERR").int(8, 1).int(9, 0x10))
            .str(14, "boom")
            .msg(15, Msg().str(1, "null pointer dereference"))
            // Map entries: key 1, value 2. The main thread comes first but didn't crash.
            .msg(16, Msg().int(1, 100).msg(2, thread(100, "main", frame(0x10, "/system/lib64/libc.so", "poll", 4))))
            .msg(16, Msg().int(1, 102).msg(2, thread(102, "gegl-opencl",
                frame(0x1234, "/vendor/lib64/libOpenCL.so", buildId = "abc123"),
                frame(0xa0, "/data/app/lib/arm64/libbrushkin_gegl.so", "Java_init", 0x2c))))
            .fixed64(22, 4096)
        assertEquals(
            """
            signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x10
            Abort message: 'boom'
            Cause: null pointer dereference
            backtrace (thread gegl-opencl, tid 102):
              #00 pc 0000000000001234  /vendor/lib64/libOpenCL.so (BuildId: abc123)
              #01 pc 00000000000000a0  /data/app/lib/arm64/libbrushkin_gegl.so (Java_init+44)

            """.trimIndent(),
            Tombstone.excerpt(tombstone.out.toByteArray()),
        )
    }

    @Test fun longBacktracesAreCut() {
        val frames = Array(45) { frame(it.toLong(), "/lib.so") }
        val text = Tombstone.excerpt(Msg().int(6, 7).msg(16, Msg().int(1, 7).msg(2, thread(7, "t", *frames))).out.toByteArray())
        assertEquals("  … 5 more frames in tombstone.pb", text.trimEnd().lines().last())
        assertEquals(42, text.trimEnd().lines().size)
    }
}
