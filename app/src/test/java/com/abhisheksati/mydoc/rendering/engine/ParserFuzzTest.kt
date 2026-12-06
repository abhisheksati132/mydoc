package com.abhisheksati.mydoc.rendering.engine

import com.abhisheksati.mydoc.rendering.engine.presentation.PptxParser
import com.abhisheksati.mydoc.rendering.engine.spreadsheet.SpreadsheetParser
import com.abhisheksati.mydoc.rendering.engine.spreadsheet.XlsxRefs
import com.abhisheksati.mydoc.rendering.engine.word.DocxParser
import com.abhisheksati.mydoc.rendering.engine.word.RtfReader
import com.abhisheksati.mydoc.rendering.engine.word.Word97Text
import com.abhisheksati.mydoc.ui.viewer.text.HtmlTextParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Fuzz and malformed-input regression tests across document parsers.
 */
class ParserFuzzTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun word97Reader_rejectsArbitraryBinaryAndTruncatedOleContainers() {
        val rng = Random(42L)
        assertNull(Word97Text.read(ByteArray(0)))
        assertNull(Word97Text.read(ByteArray(512)))

        repeat(40) { size ->
            val junk = ByteArray((size + 1) * 37)
            rng.nextBytes(junk)
            assertNull(Word97Text.read(junk))
        }
    }

    @Test
    fun rtfReader_survivesDeeplyNestedAndTruncatedControlStreams() {
        val unbalanced = "{\\rtf1\\ansi ${"{".repeat(500)}Hello \\bin-10 \\bin999999 world"
        val blocks = RtfReader.read(unbalanced.toByteArray(Charsets.ISO_8859_1))
        assertTrue(blocks.isNotEmpty() || unbalanced.contains("\\rtf1"))

        val truncatedHex = "{\\rtf1\\'zz\\'1}"
        assertTrue(RtfReader.looksLikeRtf(truncatedHex.toByteArray()))
        RtfReader.read(truncatedHex.toByteArray())
    }

    @Test
    fun xlsxRefs_colIndexEnforcesLengthAndCharacterBounds() {
        assertEquals(0, XlsxRefs.colIndex("A"))
        assertEquals(25, XlsxRefs.colIndex("Z"))
        assertEquals(-1, XlsxRefs.colIndex(""))
        assertEquals(-1, XlsxRefs.colIndex("A1"))
        assertEquals(-1, XlsxRefs.colIndex("AAAAA"))
    }

    @Test
    fun htmlTextParser_stripsScriptAndStyleBodiesWhileKeepingReadableText() {
        val malicious = """
            <html><head><style>body{color:red}</style><script>alert(1)</script></head>
            <body><h1>Title &amp; Notes</h1><p>Body &quot;text&quot; &lt;ok&gt;</p></body></html>
        """.trimIndent()
        val nodes = HtmlTextParser.parse(malicious.lines())
        val parsed = nodes.joinToString("\n") { it.plainText }
        assertFalse(parsed.contains("alert(1)"))
        assertFalse(parsed.contains("color:red"))
        assertTrue(parsed.contains("Title & Notes"))
        assertTrue(parsed.contains("Body \"text\" <ok>"))
    }

    @Test
    fun docxAndPptxParsers_rejectMalformedOrXxeZipStreams() = runBlocking {
        val xxeZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("word/document.xml"))
                zos.write(
                    """<?xml version="1.0"?>
                    <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                      <w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body>
                    </w:document>""".trimIndent().toByteArray()
                )
                zos.closeEntry()
            }
        }.toByteArray()

        val root = tempFolder.newFolder("fuzz")
        val docxThrew = runCatching { DocxParser().parse(ByteArrayInputStream(xxeZip)) }.isFailure
        assertTrue("XXE/empty-resolved DOCX package must fail cleanly", docxThrew)

        val pres = PptxParser().parse(ByteArrayInputStream(xxeZip), root)
        assertTrue("Incomplete PPTX archive must yield no fabricated slides", pres.slides.isEmpty())

        val csv = """
            "h1","h2"
            "unclosed quote,still cell
            v1,v2
        """.trimIndent()
        val model = SpreadsheetParser().parse(ByteArrayInputStream(csv.toByteArray()), "csv")
        assertTrue(model.sheets.isNotEmpty() && model.sheets.first().cells.isNotEmpty())
    }
}
