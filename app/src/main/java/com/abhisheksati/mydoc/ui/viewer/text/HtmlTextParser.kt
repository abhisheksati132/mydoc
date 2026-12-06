package com.abhisheksati.mydoc.ui.viewer.text

import java.util.Locale

internal data class HtmlSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val strike: Boolean = false
)

internal sealed class HtmlNode {
    abstract val sourceLine: Int
    abstract val plainText: String

    data class Heading(
        val level: Int,
        val spans: List<HtmlSpan>,
        override val sourceLine: Int,
        override val plainText: String
    ) : HtmlNode()

    data class Paragraph(
        val spans: List<HtmlSpan>,
        override val sourceLine: Int,
        override val plainText: String
    ) : HtmlNode()

    data class ListItem(
        val spans: List<HtmlSpan>,
        val ordered: Boolean,
        val marker: String,
        override val sourceLine: Int,
        override val plainText: String
    ) : HtmlNode()

    data class BlockQuote(
        val spans: List<HtmlSpan>,
        override val sourceLine: Int,
        override val plainText: String
    ) : HtmlNode()

    data class Preformatted(
        val text: String,
        override val sourceLine: Int
    ) : HtmlNode() {
        override val plainText: String get() = text
    }

    data class Rule(override val sourceLine: Int) : HtmlNode() {
        override val plainText: String get() = ""
    }
}

/**
 * Pure-Kotlin, offline HTML-to-blocks reader without WebView.
 *
 * Strips comments, `<script>`, `<style>`, `<noscript>`, `<svg>`, `<head>`, and `<template>`
 * sections, decodes character entities, and maps structural HTML elements onto readable reader
 * blocks while preserving approximate source line indices for search and Smart Resume.
 */
internal object HtmlTextParser {

    private val IGNORED_CONTAINERS = setOf(
        "script", "style", "noscript", "svg", "template", "head", "title", "meta", "link"
    )
    private val VOID_ELEMENTS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input", "link",
        "meta", "param", "source", "track", "wbr"
    )
    private val BLOCK_TAGS = setOf(
        "address", "article", "aside", "blockquote", "dd", "details", "div", "dl", "dt",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4",
        "h5", "h6", "header", "hgroup", "hr", "li", "main", "nav", "ol", "p", "pre",
        "section", "summary", "table", "tr", "ul"
    )

    private enum class BlockKind { PARAGRAPH, HEADING, LIST_ITEM, BLOCKQUOTE, PRE }

    private data class ListContext(val ordered: Boolean, var count: Int = 0)

    fun parse(lines: List<String>): List<HtmlNode> {
        if (lines.isEmpty()) return emptyList()
        val raw = lines.joinToString("\n")
        val nodes = mutableListOf<HtmlNode>()
        val runs = mutableListOf<HtmlSpan>()
        val textBuf = StringBuilder()

        var blockKind = BlockKind.PARAGRAPH
        var headingLevel = 2
        var blockStartLine = 0
        var activeOrdered = false
        var activeMarker = "•"
        val listStack = ArrayDeque<ListContext>()

        var boldDepth = 0
        var italicDepth = 0
        var codeDepth = 0
        var strikeDepth = 0
        var preDepth = 0
        var ignoredTag: String? = null
        var ignoredDepth = 0

        var line = 0
        var i = 0
        val len = raw.length

        fun flushRun() {
            if (textBuf.isEmpty()) return
            val decoded = decodeEntities(textBuf.toString())
            textBuf.setLength(0)
            if (decoded.isEmpty()) return
            runs += HtmlSpan(
                text = decoded,
                bold = boldDepth > 0,
                italic = italicDepth > 0,
                code = codeDepth > 0,
                strike = strikeDepth > 0
            )
        }

        fun flushBlock() {
            flushRun()
            if (runs.isEmpty()) return
            if (blockKind == BlockKind.PRE) {
                val content = runs.joinToString("") { it.text }.trimEnd('\r', '\n')
                if (content.isNotBlank()) {
                    nodes += HtmlNode.Preformatted(content, blockStartLine)
                }
                runs.clear()
                blockKind = BlockKind.PARAGRAPH
                return
            }
            val normalized = normalizeRuns(runs)
            runs.clear()
            if (normalized.isEmpty()) {
                blockKind = BlockKind.PARAGRAPH
                return
            }
            val plain = normalized.joinToString("") { it.text }
            nodes += when (blockKind) {
                BlockKind.HEADING -> HtmlNode.Heading(headingLevel, normalized, blockStartLine, plain)
                BlockKind.LIST_ITEM -> HtmlNode.ListItem(normalized, activeOrdered, activeMarker, blockStartLine, plain)
                BlockKind.BLOCKQUOTE -> HtmlNode.BlockQuote(normalized, blockStartLine, plain)
                BlockKind.PARAGRAPH, BlockKind.PRE -> HtmlNode.Paragraph(normalized, blockStartLine, plain)
            }
            blockKind = BlockKind.PARAGRAPH
        }

        fun startBlock(kind: BlockKind, level: Int = 2, ordered: Boolean = false, marker: String = "•") {
            flushBlock()
            blockKind = kind
            headingLevel = level
            blockStartLine = line
            activeOrdered = ordered
            activeMarker = marker
        }

        fun appendChar(ch: Char) {
            if (runs.isEmpty() && textBuf.isEmpty()) {
                blockStartLine = line
            }
            if (preDepth > 0) {
                textBuf.append(ch)
            } else if (ch == '\r' || ch == '\n' || ch == '\t' || ch == ' ') {
                if (textBuf.isEmpty() || !textBuf.last().isWhitespace()) {
                    textBuf.append(' ')
                }
            } else {
                textBuf.append(ch)
            }
        }

        while (i < len) {
            val ch = raw[i]
            if (ch == '\n') {
                line++
            }
            if (ch == '<') {
                if (raw.startsWith("<!--", i)) {
                    val endComment = raw.indexOf("-->", i + 4)
                    val next = if (endComment >= 0) endComment + 3 else len
                    line += countNewlines(raw, i + 1, next)
                    i = next
                    continue
                }
                if (raw.startsWith("<!", i) || raw.startsWith("<?", i)) {
                    val endDecl = raw.indexOf('>', i + 2)
                    val next = if (endDecl >= 0) endDecl + 1 else len
                    line += countNewlines(raw, i + 1, next)
                    i = next
                    continue
                }
                val closeGt = findTagEnd(raw, i + 1)
                if (closeGt < 0) {
                    if (ignoredTag == null) appendChar(ch)
                    i++
                    continue
                }
                val tagContent = raw.substring(i + 1, closeGt).trim()
                line += countNewlines(raw, i + 1, closeGt + 1)
                i = closeGt + 1
                if (tagContent.isEmpty()) continue

                val isClosing = tagContent.startsWith("/")
                val selfClosing = !isClosing && tagContent.endsWith("/")
                val nameStart = if (isClosing) 1 else 0
                var nameEnd = nameStart
                while (nameEnd < tagContent.length && !tagContent[nameEnd].isWhitespace() && tagContent[nameEnd] != '/') {
                    nameEnd++
                }
                val tagName = tagContent.substring(nameStart, nameEnd).lowercase(Locale.ROOT)
                if (tagName.isEmpty()) continue

                if (ignoredTag != null) {
                    if (tagName == ignoredTag) {
                        if (!isClosing && !selfClosing && tagName !in VOID_ELEMENTS) ignoredDepth++
                        else if (isClosing) {
                            ignoredDepth--
                            if (ignoredDepth <= 0) {
                                ignoredTag = null
                                ignoredDepth = 0
                            }
                        }
                    }
                    continue
                }

                if (!isClosing && tagName in IGNORED_CONTAINERS) {
                    if (!selfClosing && tagName !in setOf("meta", "link")) {
                        ignoredTag = tagName
                        ignoredDepth = 1
                    }
                    continue
                }

                if (isClosing) {
                    when (tagName) {
                        "b", "strong" -> { flushRun(); boldDepth = (boldDepth - 1).coerceAtLeast(0) }
                        "i", "em", "cite", "dfn" -> { flushRun(); italicDepth = (italicDepth - 1).coerceAtLeast(0) }
                        "code", "kbd", "samp", "tt" -> { flushRun(); codeDepth = (codeDepth - 1).coerceAtLeast(0) }
                        "s", "strike", "del" -> { flushRun(); strikeDepth = (strikeDepth - 1).coerceAtLeast(0) }
                        "pre" -> {
                            flushBlock()
                            preDepth = (preDepth - 1).coerceAtLeast(0)
                        }
                        "ul", "ol" -> {
                            flushBlock()
                            if (listStack.isNotEmpty()) listStack.removeLast()
                        }
                        in BLOCK_TAGS -> flushBlock()
                    }
                } else {
                    when (tagName) {
                        "br" -> {
                            if (preDepth > 0) textBuf.append('\n')
                            else flushBlock()
                        }
                        "hr" -> {
                            flushBlock()
                            nodes += HtmlNode.Rule(line)
                        }
                        "h1", "h2", "h3", "h4", "h5", "h6" -> {
                            startBlock(BlockKind.HEADING, level = tagName[1].digitToInt())
                        }
                        "ul" -> {
                            flushBlock()
                            listStack.addLast(ListContext(ordered = false))
                        }
                        "ol" -> {
                            flushBlock()
                            listStack.addLast(ListContext(ordered = true))
                        }
                        "li" -> {
                            val top = listStack.lastOrNull()
                            if (top != null && top.ordered) {
                                top.count++
                                startBlock(BlockKind.LIST_ITEM, ordered = true, marker = "${top.count}.")
                            } else {
                                startBlock(BlockKind.LIST_ITEM, ordered = false, marker = "•")
                            }
                        }
                        "blockquote" -> startBlock(BlockKind.BLOCKQUOTE)
                        "pre" -> {
                            startBlock(BlockKind.PRE)
                            if (!selfClosing) preDepth++
                        }
                        "b", "strong" -> { flushRun(); if (!selfClosing) boldDepth++ }
                        "i", "em", "cite", "dfn" -> { flushRun(); if (!selfClosing) italicDepth++ }
                        "code", "kbd", "samp", "tt" -> { flushRun(); if (!selfClosing) codeDepth++ }
                        "s", "strike", "del" -> { flushRun(); if (!selfClosing) strikeDepth++ }
                        "td", "th" -> {
                            if (textBuf.isNotEmpty() || runs.isNotEmpty()) appendChar(' ')
                        }
                        in BLOCK_TAGS -> flushBlock()
                    }
                }
                continue
            }

            if (ignoredTag == null) {
                appendChar(ch)
            }
            i++
        }

        flushBlock()
        return nodes
    }

    private fun countNewlines(s: String, start: Int, endExclusive: Int): Int {
        var count = 0
        for (idx in start until endExclusive.coerceAtMost(s.length)) {
            if (s[idx] == '\n') count++
        }
        return count
    }

    private fun findTagEnd(s: String, from: Int): Int {
        var quote: Char? = null
        var idx = from
        val limit = (from + 16_384).coerceAtMost(s.length)
        while (idx < limit) {
            val c = s[idx]
            if (quote != null) {
                if (c == quote) quote = null
            } else {
                if (c == '"' || c == '\'') quote = c
                else if (c == '>') return idx
            }
            idx++
        }
        return -1
    }

    private fun normalizeRuns(input: List<HtmlSpan>): List<HtmlSpan> {
        val trimmed = mutableListOf<HtmlSpan>()
        for (span in input) {
            val text = if (trimmed.isEmpty()) span.text.trimStart() else span.text
            if (text.isNotEmpty()) trimmed += span.copy(text = text)
        }
        while (trimmed.isNotEmpty()) {
            val last = trimmed.last()
            val t = last.text.trimEnd()
            if (t.isEmpty()) trimmed.removeAt(trimmed.lastIndex)
            else {
                trimmed[trimmed.lastIndex] = last.copy(text = t)
                break
            }
        }
        return trimmed
    }

    internal fun decodeEntities(input: String): String {
        if ('&' !in input) return input
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '&') {
                val semi = input.indexOf(';', i + 1)
                if (semi in (i + 2)..(i + 12)) {
                    val name = input.substring(i + 1, semi)
                    val decoded = decodeEntity(name)
                    if (decoded != null) {
                        out.append(decoded)
                        i = semi + 1
                        continue
                    }
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun decodeEntity(name: String): String? {
        if (name.startsWith("#x", ignoreCase = true)) {
            val cp = name.substring(2).toIntOrNull(16) ?: return null
            return if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null
        }
        if (name.startsWith("#")) {
            val cp = name.substring(1).toIntOrNull() ?: return null
            return if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null
        }
        return when (name) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos", "#39" -> "'"
            "nbsp" -> "\u00A0"
            "ndash" -> "–"
            "mdash" -> "—"
            "hellip" -> "…"
            "copy" -> "©"
            "reg" -> "®"
            "trade" -> "™"
            "lsquo" -> "‘"
            "rsquo" -> "’"
            "ldquo" -> "“"
            "rdquo" -> "”"
            "bull" -> "•"
            "middot" -> "·"
            else -> null
        }
    }
}
