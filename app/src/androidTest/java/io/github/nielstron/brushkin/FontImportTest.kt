package io.github.nielstron.brushkin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.engine.FontFiles
import io.github.nielstron.brushkin.engine.ResourceStore
import io.github.nielstron.brushkin.engine.TextSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Importing font files (and zips of them) for text layers. */
@RunWith(AndroidJUnit4::class)
class FontImportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val anton = context.assets.open("fonts/Anton-Regular.ttf").use { it.readBytes() }

    private fun freshDir() = File(context.cacheDir, "font-test-${System.nanoTime()}").also { it.deleteRecursively() }

    private fun pixels(spec: TextSpec): IntArray = spec.renderBox().let { b -> IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }.let { intArrayOf(b.width, b.height) + it } }

    @Test fun nameFromNameTable() = assertEquals("Anton", FontFiles.displayName(anton))

    @Test fun importedFontRendersAndSurvivesRestart() {
        val dir = freshDir()
        val store = ResourceStore(dir)
        assertEquals("font", store.import("downloaded.ttf", anton))
        val font = store.fonts.value.single()
        assertEquals("Anton", font.name)
        assertEquals("file:downloaded.ttf", font.family)
        val spec = TextSpec("Hello", 60f, font.family)
        assertFalse(pixels(spec).contentEquals(pixels(spec.copy(family = "sans-serif"))))

        TextSpec.userFonts = emptyMap()
        val reopened = ResourceStore(dir).apply { load() }
        assertEquals(listOf("Anton"), reopened.fonts.value.map { it.name })
        assertTrue(pixels(spec).contentEquals(pixels(TextSpec("Hello", 60f, reopened.fonts.value.single().family))))

        reopened.delete(font.file)
        assertTrue(reopened.fonts.value.isEmpty())
        assertFalse(File(dir, font.file).exists())
        assertTrue(TextSpec.userFonts.isEmpty())
        dir.deleteRecursively()
    }

    @Test fun zipKeepsVariableFontOverStaticCopies() {
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                for (name in listOf("Family-VariableFont_wght.ttf", "static/Family-Regular.ttf", "static/Family-Bold.ttf", "__MACOSX/._x.ttf", "OFL.txt")) {
                    z.putNextEntry(ZipEntry(name)); z.write(anton); z.closeEntry()
                }
            }
        }.toByteArray()
        val store = ResourceStore(freshDir())
        assertEquals("font", store.import("Family.zip", zip))
        assertEquals(listOf("Family-VariableFont_wght.ttf"), store.fonts.value.map { it.file })
    }

    @Test fun garbageIsRejectedAndNotKept() {
        val dir = freshDir()
        val store = ResourceStore(dir)
        val r = runCatching { store.import("broken.ttf", ByteArray(500) { it.toByte() }) }
        assertTrue(r.isFailure)
        assertTrue(store.fonts.value.isEmpty())
        assertFalse(File(dir, "broken.ttf").exists())
    }
}
