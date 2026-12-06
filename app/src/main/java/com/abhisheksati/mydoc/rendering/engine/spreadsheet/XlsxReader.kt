package com.abhisheksati.mydoc.rendering.engine.spreadsheet

import com.abhisheksati.mydoc.util.SecureLog
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.util.zip.ZipInputStream

object XlsxReader {

    @Volatile
    var parserFactory: () -> XmlPullParser = { com.abhisheksati.mydoc.rendering.engine.EngineXml.newPullParser() }

    const val MaxRows = 20_000
    const val MaxColumns = 1024
    private const val MaxConditionalCells = 2_000_000

    fun read(bytes: ByteArray): XlsxWorkbook = bytes.inputStream().use { read(it) }

    fun read(source: InputStream): XlsxWorkbook {
        val entries = HashMap<String, ByteArray>()
        var totalBytesRead = 0L
        val maxTotalBytes = 100L * 1024L * 1024L // 100MB maximum
        val maxEntryBytes = 25 * 1024 * 1024 // 25MB per XML entry
        val buf = ByteArray(16384)

        ZipInputStream(source).use { zip ->
            var count = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++count > 2000) throw SecurityException("Spreadsheet package has too many entries")
                val name = entry.name.replace('\\', '/').removePrefix("/")
                val output = if (isNeeded(name)) java.io.ByteArrayOutputStream(16_384) else null
                var entryBytes = 0
                while (true) {
                    val read = zip.read(buf)
                    if (read < 0) break
                    entryBytes += read
                    totalBytesRead += read
                    if (entryBytes > maxEntryBytes || totalBytesRead > maxTotalBytes) {
                        throw SecurityException("Spreadsheet package exceeds the decompression limit")
                    }
                    output?.write(buf, 0, read)
                }
                if (output != null) entries[name] = output.toByteArray()
            }
        }
        val theme = entries.entries.firstOrNull { it.key.startsWith("xl/theme/") && it.key.endsWith(".xml") }
            ?.let { parseTheme(it.value) } ?: XlsxColors.DefaultTheme
        val styles = entries["xl/styles.xml"]?.let { runCatching { parseStyles(it, theme) }.getOrNull() }
            ?: StyleTable.empty(theme)
        val shared = entries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val wbSheets = entries["xl/workbook.xml"]?.let { parseWorkbookSheets(it) } ?: emptyList()
        val rels = entries["xl/_rels/workbook.xml.rels"]?.let { parseRels(it) } ?: emptyMap()

        val worksheetPaths = entries.keys
            .filter { it.startsWith("xl/worksheets/") && it.endsWith(".xml") && !it.contains("_rels") }
            .sortedBy { Regex("sheet(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }

        val ordered: List<Triple<String, String, Boolean>> = if (wbSheets.isNotEmpty()) {
            wbSheets.mapIndexed { index, sheet ->
                val (name, rId, hidden) = sheet
                // A workbook whose relationship part is missing or stale still names its sheets in
                // order; resolving by position keeps the real names instead of dropping the sheet
                // and reporting an empty workbook.
                val target = rels[rId] ?: worksheetPaths.getOrNull(index)
                // A sheet the workbook names but whose part cannot be found is kept in the list with
                // an unresolvable path, so the reader records it as failed. Dropping it here is how a
                // workbook lost a sheet without anyone being told.
                val path = when {
                    target == null -> ""
                    target.startsWith("/") -> target.drop(1)
                    else -> {
                        // Some writers already give the package path; prefixing it unconditionally
                        // produced "xl/xl/worksheets/...", which the entry map never contains.
                        val clean = target.removePrefix("./")
                        if (clean.startsWith("xl/")) clean else "xl/$clean"
                    }
                }
                Triple(name, path, hidden)
            }
        } else {
            entries.keys.filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
                .sortedBy { Regex("sheet(\\d+)\\.xml").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }
                .map { p -> Triple("Sheet " + (Regex("sheet(\\d+)").find(p)?.groupValues?.get(1) ?: ""), p, false) }
        }
        val sheets = ordered.map { (name, path, hidden) ->
            XlsxSheet(name, path).also { s ->
                s.hidden = hidden
                val entry = entries[path]
                if (entry == null) {
                    s.parseFailure = "the workbook names this sheet but its part is missing"
                } else {
                    try {
                        parseWorksheet(entry, s)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Recorded, not swallowed: an empty sheet and a sheet that could not be read
                        // are different claims about the user's file.
                        s.parseFailure = e.message ?: e.javaClass.simpleName
                        SecureLog.warn("XlsxReader", "a worksheet could not be parsed", e) { s.name }
                    }
                }
            }
        }
        sheets.forEach { applyConditionalFills(it, styles) }
        val workbookBytes = entries["xl/workbook.xml"]
        return XlsxWorkbook(
            sheets, styles, shared,
            editable = workbookBytes != null,
            date1904 = workbookBytes?.let(::uses1904DateSystem) ?: false
        )
    }

    /** Applies supported numeric cellIs rules to populated cells only; range size never drives work. */
    private fun applyConditionalFills(sheet: XlsxSheet, styles: StyleTable) {
        var examined = 0
        for (rule in sheet.conditionalRules.sortedBy { it.priority }) {
            val fill = styles.differentialFill(rule.differentialStyle) ?: continue
            val bounds = rule.range
            val lastRow = minOf(bounds.r2, MaxRows - 1)
            val lastCol = minOf(bounds.c2, MaxColumns - 1)
            if (bounds.r1 > lastRow || bounds.c1 > lastCol) continue
            val firstRow = sheet.rows.ceilingKey(bounds.r1) ?: continue
            val endRow = sheet.rows.floorKey(lastRow) ?: continue
            if (firstRow > endRow) continue
            for ((rowIndex, row) in sheet.rows.subMap(firstRow, true, endRow, true)) {
                val firstCol = row.cells.ceilingKey(bounds.c1) ?: continue
                val endCol = row.cells.floorKey(lastCol) ?: continue
                if (firstCol > endCol) continue
                for ((colIndex, cell) in row.cells.subMap(firstCol, true, endCol, true)) {
                    if (++examined > MaxConditionalCells) return
                    if (sheet.conditionalFills.containsKey(rowIndex to colIndex)) continue
                    val value = cell.raw.toDoubleOrNull() ?: continue
                    if (cell.type !in setOf("", "n")) continue
                    val args = rule.formulas.map { it.removePrefix("=").toDoubleOrNull() }
                    if (args.any { it == null }) continue
                    val matches = when (rule.operator) {
                        "equal" -> args.getOrNull(0)?.let { value == it } == true
                        "notEqual" -> args.getOrNull(0)?.let { value != it } == true
                        "greaterThan" -> args.getOrNull(0)?.let { value > it } == true
                        "lessThan" -> args.getOrNull(0)?.let { value < it } == true
                        "greaterThanOrEqual" -> args.getOrNull(0)?.let { value >= it } == true
                        "lessThanOrEqual" -> args.getOrNull(0)?.let { value <= it } == true
                        "between", "notBetween" -> {
                            val lo = args.getOrNull(0); val hi = args.getOrNull(1)
                            if (lo == null || hi == null) false
                            else (value in minOf(lo, hi)..maxOf(lo, hi)) == (rule.operator == "between")
                        }
                        else -> false
                    }
                    if (matches) sheet.conditionalFills[rowIndex to colIndex] = fill
                }
            }
        }
    }

    private fun uses1904DateSystem(bytes: ByteArray): Boolean {
        val p = parser(bytes)
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && p.local == "workbookPr") {
                return p.attr("date1904").let { it == "1" || it.equals("true", ignoreCase = true) }
            }
            ev = p.next()
        }
        return false
    }

    private fun isNeeded(n: String): Boolean =
        n == "xl/workbook.xml" || n == "xl/_rels/workbook.xml.rels" || n == "xl/sharedStrings.xml" ||
            n == "xl/styles.xml" || (n.startsWith("xl/theme/") && n.endsWith(".xml")) ||
            (n.startsWith("xl/worksheets/") && n.endsWith(".xml") && !n.contains("_rels"))

    private fun parser(bytes: ByteArray): XmlPullParser = parserFactory().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        setInput(bytes.inputStream(), "UTF-8")
    }

    private val XmlPullParser.local: String get() = name.substringAfter(':')

    private fun XmlPullParser.attr(n: String): String? {
        for (i in 0 until attributeCount) {
            val an = getAttributeName(i)
            if (an == n || an.substringAfter(':') == n && !an.startsWith("xmlns")) return getAttributeValue(i)
        }
        return null
    }

    private fun XmlPullParser.attrMap(): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        for (i in 0 until attributeCount) m[getAttributeName(i)] = getAttributeValue(i)
        return m
    }

    private fun readEl(p: XmlPullParser, nestDepth: Int = 0): XmlEl {
        if (nestDepth > 64) {
            throw IllegalStateException("XML nesting exceeds safe depth limit")
        }
        val el = XmlEl(p.local, p.attrMap())
        val depth = p.depth
        var sb: StringBuilder? = null
        while (true) {
            when (p.next()) {
                XmlPullParser.START_TAG -> el.children.add(readEl(p, nestDepth + 1))
                XmlPullParser.TEXT -> (sb ?: StringBuilder().also { sb = it }).append(p.text)
                XmlPullParser.END_TAG -> if (p.depth == depth) break
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        sb?.toString()?.takeIf { el.children.isEmpty() || it.isNotBlank() }?.let { el.text = it }
        return el
    }

    fun parseTheme(bytes: ByteArray): IntArray = runCatching {
        val p = parser(bytes)
        val byName = HashMap<String, Int>()
        var inScheme = false
        var current: String? = null
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (val n = p.local) {
                    "clrScheme" -> inScheme = true
                    "dk1", "lt1", "dk2", "lt2", "accent1", "accent2", "accent3", "accent4", "accent5", "accent6", "hlink", "folHlink" ->
                        if (inScheme) current = n
                    "srgbClr" -> if (inScheme && current != null) {
                        p.attr("val")?.let { XlsxColors.parseHex(it) }?.let { color -> byName[current] = color }
                        current = null
                    }
                    "sysClr" -> if (inScheme && current != null) {
                        // lastClr is missing on some writers; fall back to the theme window colour
                        // instead of dropping the entry, which an empty-string lastClr used to do.
                        val hex = p.attr("lastClr")?.takeIf { it.isNotEmpty() }
                            ?: if (p.attr("val") == "window") "FFFFFF" else "000000"
                        XlsxColors.parseHex(hex)?.let { color -> byName[current] = color }
                        current = null
                    }
                }
            } else if (ev == XmlPullParser.END_TAG && p.local == "clrScheme") break
            ev = p.next()
        }
        val order = listOf("lt1", "dk1", "lt2", "dk2", "accent1", "accent2", "accent3", "accent4", "accent5", "accent6", "hlink", "folHlink")
        IntArray(order.size) { i -> byName[order[i]] ?: XlsxColors.DefaultTheme[i] }
    }.getOrDefault(XlsxColors.DefaultTheme)

    fun parseStyles(bytes: ByteArray, theme: IntArray): StyleTable {
        val p = parser(bytes)
        val fonts = mutableListOf<XmlEl>()
        val fills = mutableListOf<XmlEl>()
        val borders = mutableListOf<XmlEl>()
        val dxfs = mutableListOf<XmlEl>()
        val xfs = mutableListOf<XmlEl>()
        val numFmts = HashMap<Int, String>()
        var indexed: IntArray? = null
        var styleXfs = 0
        var section = ""
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                val n = p.local
                if (p.depth == 2) section = n
                when {
                    section == "numFmts" && n == "numFmt" -> {
                        val id = p.attr("numFmtId")?.toIntOrNull()
                        val code = p.attr("formatCode")
                        if (id != null && code != null) numFmts[id] = code
                    }
                    section == "fonts" && n == "font" && p.depth == 3 -> fonts.add(readEl(p))
                    section == "fills" && n == "fill" && p.depth == 3 -> fills.add(readEl(p))
                    section == "borders" && n == "border" && p.depth == 3 -> borders.add(readEl(p))
                    section == "cellXfs" && n == "xf" && p.depth == 3 -> xfs.add(readEl(p))
                    section == "cellStyleXfs" && n == "xf" && p.depth == 3 -> styleXfs++
                    section == "dxfs" && n == "dxf" && p.depth == 3 -> dxfs.add(readEl(p))
                    section == "colors" && n == "indexedColors" -> {
                        val el = readEl(p)
                        indexed = el.children.filter { it.name == "rgbColor" }
                            .map { XlsxColors.parseHex(it.attrs["rgb"] ?: "") ?: 0xFF000000.toInt() }.toIntArray()
                    }
                }
            }
            ev = p.next()
        }
        return StyleTable(fonts, fills, borders, xfs, numFmts, theme, indexed, styleXfs, true, dxfs)
    }

    fun parseSharedStrings(bytes: ByteArray): List<RichText> {
        val out = ArrayList<RichText>()
        val p = parser(bytes)
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && p.local == "si") out.add(readStringItem(p))
            ev = p.next()
        }
        return out
    }

    private fun readStringItem(p: XmlPullParser): RichText {
        val el = readEl(p)
        val sb = StringBuilder()
        val runs = ArrayList<TextRun>()
        var sawRun = false
        for (c in el.children) {
            when (c.name) {
                "t" -> sb.append(c.text ?: "")
                "r" -> {
                    sawRun = true
                    val start = sb.length
                    for (t in c.children) if (t.name == "t") sb.append(t.text ?: "")
                    runs.add(TextRun(start, sb.length, c.child("rPr")))
                }
            }
        }
        return RichText(sb.toString(), if (sawRun) runs else null)
    }

    private fun parseWorkbookSheets(bytes: ByteArray): List<Triple<String, String, Boolean>> {
        val out = mutableListOf<Triple<String, String, Boolean>>()
        val p = parser(bytes)
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && p.local == "sheet") {
                val name = p.attr("name") ?: "Sheet"
                var rId = ""
                for (i in 0 until p.attributeCount) if (p.getAttributeName(i).endsWith(":id")) rId = p.getAttributeValue(i)
                val state = p.attr("state")
                out.add(Triple(name, rId, state == "hidden" || state == "veryHidden"))
            }
            ev = p.next()
        }
        return out
    }

    private fun parseRels(bytes: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        val p = parser(bytes)
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && p.local == "Relationship") {
                val id = p.attr("Id") ?: ""
                if (id.isNotEmpty()) out[id] = p.attr("Target") ?: ""
            }
            ev = p.next()
        }
        return out
    }

    fun parseWorksheet(bytes: ByteArray, sheet: XlsxSheet) {
        val p = parser(bytes)
        var rowIdx = -1
        var row: RowData? = null
        var nextCol = 0
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (p.local) {
                    "sheetPr" -> Unit
                    "tabColor" -> sheet.tabColor = ColorSpec.fromAttrs(p.attrMap())
                    "sheetView" -> if (p.attr("showGridLines") == "0" || p.attr("showGridLines") == "false") sheet.showGridLines = false
                    "pane" -> {
                        val state = p.attr("state")
                        if (state == "frozen" || state == "frozenSplit") {
                            sheet.frozenCols = p.attr("xSplit")?.toDoubleOrNull()?.toInt()?.coerceIn(0, 20) ?: 0
                            sheet.frozenRows = p.attr("ySplit")?.toDoubleOrNull()?.toInt()?.coerceIn(0, 50) ?: 0
                        }
                    }
                    "sheetFormatPr" -> {
                        p.attr("defaultRowHeight")?.toFloatOrNull()?.let { sheet.defaultRowHeightPt = it }
                        val dcw = p.attr("defaultColWidth")?.toFloatOrNull()
                        val base = p.attr("baseColWidth")?.toFloatOrNull()
                        sheet.defaultColWidthChars = dcw ?: base?.let { it + 0.43f } ?: 8.43f
                    }
                    "col" -> {
                        val min = p.attr("min")?.toIntOrNull() ?: 1
                        val max = (p.attr("max")?.toIntOrNull() ?: min).coerceAtMost(MaxColumns)
                        val info = ColumnInfo(p.attr("width")?.toFloatOrNull(), p.attr("hidden").isTrue(), p.attr("style")?.toIntOrNull() ?: -1)
                        for (c in min..max) if (c >= 1) sheet.cols[c - 1] = info
                    }
                    "row" -> {
                        val parsedR = p.attr("r")?.toIntOrNull()
                        rowIdx = if (parsedR != null) (parsedR.coerceAtLeast(1) - 1) else (rowIdx + 1).coerceAtLeast(0)
                        if (rowIdx >= MaxRows) { sheet.truncated = true; return }
                        val rd = RowData(
                            heightPt = if (p.attr("customHeight").isTrue() || p.attr("ht") != null) p.attr("ht")?.toFloatOrNull() else null,
                            hidden = p.attr("hidden").isTrue(),
                            style = if (p.attr("customFormat").isTrue()) p.attr("s")?.toIntOrNull() ?: -1 else -1
                        )
                        sheet.rows[rowIdx] = rd
                        row = rd
                        nextCol = 0
                    }
                    "c" -> {
                        val rd = row
                        if (rd != null) {
                            val ref = p.attr("r")
                            val col = ref?.let { XlsxRefs.parseCell(it)?.second } ?: nextCol
                            nextCol = col + 1
                            val cell = readCell(p)
                            if (col < MaxColumns) {
                                if (cell != null) rd.cells[col] = cell
                            } else if (sheet.parseFailure == null) {
                                // Dropping a column silently is how a wide sheet looked complete
                                // while half of it was missing; the sheet says so instead.
                                sheet.parseFailure = "columns beyond $MaxColumns are not shown"
                            }
                        }
                    }
                    "mergeCell" -> p.attr("ref")?.let { XlsxRefs.parseRange(it) }?.let { sheet.merges.add(it) }
                    "dataValidation" -> readValidation(p)?.let { sheet.validations.add(it) }
                    "conditionalFormatting" -> readConditionalFormatting(p)?.let(sheet.conditionalRules::addAll)
                }
            }
            ev = p.next()
        }
    }

    private fun readCell(p: XmlPullParser): CellData? {
        val type = p.attr("t") ?: ""
        val style = p.attr("s")?.toIntOrNull() ?: 0
        val el = readEl(p)
        val v = el.child("v")?.text ?: ""
        val f = el.child("f")?.let { FormulaSpec(it.text ?: "", it.attrs["t"], it.attrs["si"], it.attrs["ref"]) }
        var rich: RichText? = null
        var raw = v
        if (type == "inlineStr") {
            el.child("is")?.let { isEl ->
                val sb = StringBuilder()
                val runs = ArrayList<TextRun>()
                var sawRun = false
                for (c in isEl.children) when (c.name) {
                    "t" -> sb.append(c.text ?: "")
                    "r" -> {
                        sawRun = true
                        val s = sb.length
                        for (t in c.children) if (t.name == "t") sb.append(t.text ?: "")
                        runs.add(TextRun(s, sb.length, c.child("rPr")))
                    }
                }
                raw = sb.toString()
                rich = RichText(raw, if (sawRun) runs else null)
            }
        }
        if (raw.isEmpty() && f == null && style == 0) return null
        return CellData(type, raw, style, f, rich)
    }

    private fun readValidation(p: XmlPullParser): DataValidation? {
        val type = p.attr("type")
        val sqrefAttr = p.attr("sqref")
        val allowBlank = p.attr("allowBlank").isTrue()
        val showDropDown = p.attr("showDropDown").isTrue()
        val strict = p.attr("showErrorMessage").isTrue() && (p.attr("errorStyle") ?: "stop") == "stop"
        val prompt = p.attr("prompt")
        val el = readEl(p)
        val f1 = el.child("formula1")?.let { it.text ?: it.child("f")?.text }
        val sqref = sqrefAttr ?: el.child("sqref")?.text ?: return null
        val ranges = XlsxRefs.parseSqref(sqref)
        if (ranges.isEmpty()) return null
        return DataValidation(
            ranges, if (type == "list") ValidationKind.LIST else ValidationKind.OTHER,
            f1?.trim(), allowBlank, showDropDown, strict, prompt
        )
    }

    private fun readConditionalFormatting(p: XmlPullParser): List<CellConditionalRule>? {
        val ranges = XlsxRefs.parseSqref(p.attr("sqref") ?: return null)
        if (ranges.isEmpty()) return null
        val formatting = readEl(p)
        return formatting.children.asSequence()
            .filter { it.name == "cfRule" && it.attrs["type"] == "cellIs" }
            .flatMap { rule ->
                val operator = rule.attrs["operator"] ?: return@flatMap emptySequence()
                val dxf = rule.attrs["dxfId"]?.toIntOrNull() ?: return@flatMap emptySequence()
                val priority = rule.attrs["priority"]?.toIntOrNull() ?: Int.MAX_VALUE
                val formulas = rule.children.filter { it.name == "formula" }.mapNotNull { it.text?.trim() }
                if (formulas.isEmpty()) emptySequence()
                else ranges.asSequence().map { range -> CellConditionalRule(range, operator, formulas, dxf, priority) }
            }.toList()
    }
}
