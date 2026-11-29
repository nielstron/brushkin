package io.github.nielstron.brushkin

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.export.ImageImport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ExternalImageCorpusTest {
    @Test fun opensCorpus() {
        val filename = InstrumentationRegistry.getArguments().getString("corpusFile")
        assumeNotNull(filename)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val failures = mutableListOf<String>()
        ZipFile(File(instrumentation.targetContext.cacheDir, filename!!)).use { archive ->
            val manifest = archive.getInputStream(archive.getEntry("cases.json")).bufferedReader().use { it.readText() }
            val cases = JSONObject(manifest).getJSONArray("cases")
            for (i in 0 until cases.length()) {
                val case = cases.getJSONObject(i)
                val id = case.getString("id")
                val bytes = archive.getInputStream(archive.getEntry(id)).use { it.readBytes() }
                val result = try {
                    checkImport(case, bytes)
                    "PASS $id"
                } catch (e: AssertionError) {
                    "FAIL $id: ${e.message}".also(failures::add)
                } catch (e: Exception) {
                    "FAIL $id: $e".also(failures::add)
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$result") })
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun checkImport(case: JSONObject, bytes: ByteArray) {
        val name = case.getString("filename")
        val document = try {
            ImageImport.open(bytes, name)
        } catch (e: Exception) {
            if (!case.has("reject") || e !is IOException && e !is IllegalArgumentException) throw e
            if (case.get("reject") is String) assertEquals("error type", case.getString("reject"), e.javaClass.name)
            return
        }
        if (case.has("reject")) fail("opened an image that should be rejected")
        val stack = document.stack
        assertEquals("width", case.getInt("width"), stack.width)
        assertEquals("height", case.getInt("height"), stack.height)
        assertEquals("layers", case.getInt("layers"), stack.layers.size)
        if (case.has("warning")) assertEquals("metadata warning", case.getBoolean("warning"), document.metadataWarning)
        if (case.has("resolution")) assertEquals("dpi", case.getInt("resolution"), stack.exportMetadata.resolution)
        if (case.has("loops")) assertEquals("animation plays", case.getInt("loops"), stack.exportMetadata.animationLoops)
        for (i in stack.layers.indices) {
            val layer = stack.layers[i]
            case.optJSONArray("names")?.let { assertEquals("layer $i name", it.getString(i), layer.name) }
            case.optJSONArray("visible")?.let { assertEquals("layer $i visible", it.getBoolean(i), layer.visible) }
            case.optJSONArray("durations")?.let {
                assertTrue("layer $i duration: ${layer.name}", "(${it.getInt(i)}ms)" in layer.name)
            }
        }
        val samples = case.optJSONArray("samples") ?: JSONArray()
        for (i in 0 until samples.length()) {
            val sample = samples.getJSONArray(i)
            val layer = sample.getInt(0)
            val x = sample.getInt(1)
            val y = sample.getInt(2)
            val expected = sample.getString(3).toLong(16).toInt()
            val tolerance = sample.getInt(4)
            val actual = stack.layers[layer].pixels.readRows(y, y + 1)[x]
            val channels = if (expected ushr 24 == 0) listOf(24) else listOf(24, 16, 8, 0)
            val matches = channels.all { shift ->
                abs((expected ushr shift and 255) - (actual ushr shift and 255)) <= tolerance
            }
            assertTrue("layer $layer ($x,$y) expected %08x ±%d, got %08x".format(expected, tolerance, actual), matches)
        }
    }
}
