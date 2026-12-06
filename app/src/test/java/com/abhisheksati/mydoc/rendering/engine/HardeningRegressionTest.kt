package com.abhisheksati.mydoc.rendering.engine

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.graphics.Color
import com.abhisheksati.mydoc.designsystem.tokens.DarkAppColors
import com.abhisheksati.mydoc.designsystem.tokens.LightAppColors
import com.abhisheksati.mydoc.domain.model.DocumentLoadException
import com.abhisheksati.mydoc.rendering.engine.spreadsheet.SpreadsheetParser
import com.abhisheksati.mydoc.rendering.engine.word.RtfReader
import com.abhisheksati.mydoc.security.BiometricLockHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.pow

class HardeningRegressionTest {

    @Test
    fun `RtfReader handles max-int bin length without signed overflow`() {
        val maliciousRtf = "{\\rtf1\\ansi\\bin2147483647 Hello}".toByteArray(Charsets.ISO_8859_1)
        val blocks = RtfReader.read(maliciousRtf)
        assertTrue("Overflowed \\bin count must not produce fabricated blocks", blocks.isEmpty())
    }

    @Test
    fun `SpreadsheetParser rejects ODS archives exceeding max entry limit`() = runBlocking {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            repeat(2005) { idx ->
                zos.putNextEntry(ZipEntry("entry_$idx.txt"))
                zos.write(byteArrayOf('a'.code.toByte()))
                zos.closeEntry()
            }
        }
        val parser = SpreadsheetParser()
        val failed = runCatching {
            parser.parse(ByteArrayInputStream(baos.toByteArray()), "ods")
        }
        assertTrue("ODS archive > 2000 entries must be rejected cleanly", failed.isFailure)
        assertTrue(failed.exceptionOrNull() is DocumentLoadException)
    }

    @Test
    fun `PptxParser extractPicturesFromStream aborts quickly on repeated unmatched JPEG markers`() {
        val bytes = ByteArray(256 * 1024)
        var offset = 0
        repeat(200) {
            bytes[offset] = 0xFF.toByte()
            bytes[offset + 1] = 0xD8.toByte()
            bytes[offset + 2] = 0xFF.toByte()
            offset += 1024
        }
        val output = mutableListOf<ByteArray>()
        com.abhisheksati.mydoc.rendering.engine.presentation.PptxParser()
            .extractPicturesFromStream(bytes, output)
        assertTrue(output.isEmpty())
    }

    @Test
    fun `RendererSlot swap and take separate atomic detachment from native close`() {
        var closedA = 0
        var closedB = 0
        val rendererA = fakeRenderer { closedA++ }
        val rendererB = fakeRenderer { closedB++ }

        val slot = RendererSlot()
        assertEquals(0, slot.liveCount)

        assertNull(slot.swap(rendererA))
        assertEquals(1, slot.liveCount)
        assertSame(rendererA, slot.current)
        assertEquals(0, closedA)

        val displaced = slot.swap(rendererB)
        assertSame(rendererA, displaced)
        assertSame(rendererB, slot.current)
        assertEquals("swap must not close displaced renderer on the caller thread", 0, closedA)

        val taken = slot.take()
        assertSame(rendererB, taken)
        assertEquals(0, slot.liveCount)
        assertNull(slot.current)
        assertEquals("take must leave close to off-thread cleanup", 0, closedB)
    }

    @Test
    fun `BiometricLockHelper isDeviceSecure fails closed when KeyguardManager is missing`() {
        val ctx = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = null
        }
        assertFalse(BiometricLockHelper.isDeviceSecure(ctx as Context))
    }

    @Test
    fun `AppColors meet WCAG AA 4_5 contrast for error and dark document accents`() {
        assertTrue(
            "LightAppColors.error vs surface must be >= 4.5:1",
            contrastRatio(LightAppColors.error, LightAppColors.surface) >= 4.5
        )
        assertTrue(
            "LightAppColors.error vs background must be >= 4.5:1",
            contrastRatio(LightAppColors.error, LightAppColors.background) >= 4.5
        )
        assertTrue(
            "DarkAppColors.error vs surfaceMuted must be >= 4.5:1",
            contrastRatio(DarkAppColors.error, DarkAppColors.surfaceMuted) >= 4.5
        )
        assertTrue(
            "DarkAppColors.documentKind vs documentContainer must be >= 4.5:1",
            contrastRatio(DarkAppColors.documentKind, DarkAppColors.documentContainer) >= 4.5
        )
    }

    @Test
    fun `ArchiveMember name handles trailing slash and XlsxRefs colIndex bounds long names`() {
        val dir = com.abhisheksati.mydoc.domain.archive.ArchiveMember(
            path = "folder/subfolder/",
            bytes = 0L,
            directory = true
        )
        assertEquals("subfolder", dir.name)
        assertEquals(-1, com.abhisheksati.mydoc.rendering.engine.spreadsheet.XlsxRefs.colIndex("ZZZZZZZ"))
        assertEquals(0, com.abhisheksati.mydoc.rendering.engine.spreadsheet.XlsxRefs.colIndex("A"))
    }

    private fun fakeRenderer(onClose: () -> Unit): DocumentRenderer = object : DocumentRenderer {
        override val pageCount: Int = 1
        override val isPasswordProtected: Boolean = false
        override fun authenticatePassword(password: String): Boolean = true
        override fun getPageSize(pageIndex: Int): Pair<Float, Float> = 100f to 100f
        override fun renderPage(
            pageIndex: Int,
            scale: Float,
            mode: com.abhisheksati.mydoc.domain.model.ReadingMode
        ) = null

        override fun search(query: String, isCancelled: () -> Boolean): List<SearchMatch> = emptyList()

        override fun getOutline(): List<OutlineItem> = emptyList()

        override fun close() = onClose()
    }

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val bright = maxOf(l1, l2)
        val dark = minOf(l1, l2)
        return (bright + 0.05) / (dark + 0.05)
    }

    private fun relativeLuminance(c: Color): Double {
        fun channel(v: Float): Double =
            if (v <= 0.03928f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }
}
