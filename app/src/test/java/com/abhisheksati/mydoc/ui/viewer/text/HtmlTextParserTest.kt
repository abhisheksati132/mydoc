package com.abhisheksati.mydoc.ui.viewer.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlTextParserTest {

    @Test
    fun stripsScriptsStylesHeadAndComments() {
        val html = listOf(
            "<!DOCTYPE html>",
            "<html>",
            "<head><title>Hidden Title</title><style>body { color: red; }</style></head>",
            "<body>",
            "<!-- secret comment -->",
            "<script>alert('xss')</script>",
            "<h1>Welcome &amp; Hello</h1>",
            "<p>Visible <strong>content</strong> here.</p>",
            "</body>",
            "</html>"
        )
        val nodes = HtmlTextParser.parse(html)
        assertEquals(2, nodes.size)
        val h1 = nodes[0] as HtmlNode.Heading
        assertEquals(1, h1.level)
        assertEquals("Welcome & Hello", h1.plainText)
        val p = nodes[1] as HtmlNode.Paragraph
        assertEquals("Visible content here.", p.plainText)
        assertTrue(p.spans.any { it.text == "content" && it.bold })
        assertFalse(nodes.any { it.plainText.contains("Hidden") || it.plainText.contains("alert") || it.plainText.contains("secret") })
    }

    @Test
    fun parsesListsBlockquotesPreAndRules() {
        val html = listOf(
            "<ul><li>First</li><li>Second</li></ul>",
            "<ol><li>One</li><li>Two</li></ol>",
            "<blockquote>Quoted <em>line</em></blockquote>",
            "<hr/>",
            "<pre>line 1\n  line 2</pre>"
        )
        val nodes = HtmlTextParser.parse(html)
        assertEquals(7, nodes.size)
        val ul1 = nodes[0] as HtmlNode.ListItem
        assertFalse(ul1.ordered)
        assertEquals("•", ul1.marker)
        assertEquals("First", ul1.plainText)

        val ol2 = nodes[3] as HtmlNode.ListItem
        assertTrue(ol2.ordered)
        assertEquals("2.", ol2.marker)
        assertEquals("Two", ol2.plainText)

        val quote = nodes[4] as HtmlNode.BlockQuote
        assertTrue(quote.spans.any { it.text == "line" && it.italic })

        assertTrue(nodes[5] is HtmlNode.Rule)

        val pre = nodes[6] as HtmlNode.Preformatted
        assertEquals("line 1\n  line 2", pre.text)
    }

    @Test
    fun decodesNumericAndNamedEntitiesSafely() {
        val decoded = HtmlTextParser.decodeEntities("5 &lt; 10 &amp; &#65; &#x42; &mdash; &#x1F600; &#xD800; &unknown;")
        assertEquals("5 < 10 & A B — \uD83D\uDE00 &#xD800; &unknown;", decoded)
    }
}
