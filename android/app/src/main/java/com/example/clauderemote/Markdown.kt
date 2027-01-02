package com.example.clauderemote

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan

/**
 * 轻量 Markdown → Spannable 渲染器（不引第三方库，离线可构建）。
 * 覆盖对话里常见的语法：标题、粗体/斜体/删除线、行内代码、围栏代码块、列表/任务列表、
 * 引用、分隔线、表格（按行渲染）、链接与裸 URL。
 * 刻意不做完整 CommonMark：`_` 不当作强调（避免把 snake_case / 文件名里的下划线误渲染）。
 */
object Markdown {

    class Style(
        val text: Int,
        val muted: Int,
        val accent: Int,
        val codeBg: Int,
        val density: Float,   // dp → px：行内尺寸的换算
        val onLink: ((String) -> Unit)? = null,
        val border: Int = 0,
    )

    enum class TableAlign { LEFT, CENTER, RIGHT }

    sealed class Block {
        data class RichText(val markdown: String) : Block()
        data class Table(
            val headers: List<String>,
            val alignments: List<TableAlign>,
            val rows: List<List<String>>,
            val rawMarkdown: String,
        ) : Block()
        data class Code(val lang: String, val code: String) : Block()
    }

    private const val MONO = "monospace"
    private val FENCE_RE = Regex("^\\s{0,3}(`{3,}|~{3,})\\s*([^`\\s]*)\\s*$")
    private val CLOSE_RE = Regex("^\\s{0,3}(`{3,}|~{3,})\\s*$")
    private val HEADING_RE = Regex("^\\s{0,3}(#{1,6})\\s+(.*?)\\s*#*\\s*$")
    private val HR_RE = Regex("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$")
    private val BULLET_RE = Regex("^(\\s*)[-*+]\\s+(.*)$")
    private val ORDERED_RE = Regex("^(\\s*)(\\d{1,9})[.)]\\s+(.*)$")
    private val TASK_RE = Regex("^\\[([ xX])\\]\\s+(.*)$")
    private val QUOTE_RE = Regex("^\\s{0,3}>\\s?(.*)$")
    private val TABLE_SEP_RE = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?\\s*$")

    /** 快速判断是否含需要独立视图承载的块（表格或围栏代码块）。 */
    fun hasBlockElements(raw: String): Boolean =
        raw.indexOf("```") >= 0 || raw.indexOf("~~~") >= 0 || (raw.indexOf('|') >= 0 && raw.indexOf('-') >= 0)

    /**
     * 把 Markdown 拆成有序块列表：富文本段、表格块、围栏代码块。
     * 表格与代码块由独立原生控件承载（支持横/竖版切换、横向滚动、复制、全屏查看），
     * 其余段落继续交给 render() 输出 Spannable。
     */
    fun parseBlocks(raw: String): List<Block> {
        if (raw.isEmpty()) return emptyList()
        if (!hasBlockElements(raw)) return listOf(Block.RichText(raw))
        val src = raw.replace("\r\n", "\n").replace('\r', '\n')
        val lines = src.split('\n')
        val blocks = ArrayList<Block>()
        val textBuf = ArrayList<String>()

        fun flushText() {
            var s = 0
            var e = textBuf.size
            while (s < e && textBuf[s].isBlank()) s++
            while (e > s && textBuf[e - 1].isBlank()) e--
            if (s < e) {
                blocks.add(Block.RichText(textBuf.subList(s, e).joinToString("\n")))
            }
            textBuf.clear()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val open = FENCE_RE.find(line)
            if (open != null) {
                flushText()
                val fenceChar = open.groupValues[1][0]
                val fenceLen = open.groupValues[1].length
                val lang = open.groupValues[2].trim()
                val codeBuf = ArrayList<String>()
                i++
                while (i < lines.size) {
                    val m = CLOSE_RE.find(lines[i])
                    if (m != null && m.groupValues[1][0] == fenceChar && m.groupValues[1].length >= fenceLen) {
                        i++
                        break
                    }
                    codeBuf.add(lines[i])
                    i++
                }
                blocks.add(Block.Code(lang, codeBuf.joinToString("\n")))
                continue
            }
            if (line.contains('|') && i + 1 < lines.size && TABLE_SEP_RE.matches(lines[i + 1])) {
                flushText()
                val rawLines = ArrayList<String>()
                rawLines.add(line)
                rawLines.add(lines[i + 1])
                val headers = tableCells(line)
                val sepCells = tableCells(lines[i + 1])
                val rows = ArrayList<List<String>>()
                i += 2
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    rawLines.add(lines[i])
                    rows.add(tableCells(lines[i]))
                    i++
                }
                val colCount = maxOf(headers.size, sepCells.size, rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
                val normHeaders = List(colCount) { idx -> headers.getOrElse(idx) { "" } }
                val aligns = List(colCount) { idx ->
                    val s = sepCells.getOrElse(idx) { "" }.trim()
                    when {
                        s.startsWith(":") && s.endsWith(":") -> TableAlign.CENTER
                        s.endsWith(":") -> TableAlign.RIGHT
                        else -> TableAlign.LEFT
                    }
                }
                val normRows = rows.map { r -> List(colCount) { idx -> r.getOrElse(idx) { "" } } }
                blocks.add(Block.Table(normHeaders, aligns, normRows, rawLines.joinToString("\n")))
                continue
            }
            textBuf.add(line)
            i++
        }
        flushText()
        return blocks
    }

    /** 仅渲染行内 Markdown（供表格单元格等处复用）。 */
    fun renderInline(src: String, st: Style, bold: Boolean = false): CharSequence {
        if (src.isEmpty()) return ""
        val out = SpannableStringBuilder()
        inline(src, out, st, Refs(), bold = bold, linkColor = st.accent)
        return out
    }

    fun render(raw: String, st: Style, baseSize: Float): CharSequence {
        if (raw.isEmpty()) return ""
        if (!hasSyntax(raw)) return raw
        val src = raw.replace("\r\n", "\n").replace('\r', '\n')
        val lines = src.split('\n')
        val out = SpannableStringBuilder()
        val padV = 5f * st.density
        val padL = (10f * st.density).toInt()
        val rad = 6f * st.density
        val tb = Refs()

        val fenceRe = FENCE_RE
        val closeRe = CLOSE_RE
        val headingRe = HEADING_RE
        val hrRe = HR_RE
        val bulletRe = BULLET_RE
        val orderedRe = ORDERED_RE
        val taskRe = TASK_RE
        val quoteRe = QUOTE_RE
        val sepRe = TABLE_SEP_RE

        var fenceChar = '\u0000'
        var fenceLen = 0
        var codeStart = -1
        var codeEnd = -1
        var codeLines = 0
        var pendingBlank = false

        fun nl() {
            if (out.isEmpty()) { pendingBlank = false; return }
            if (out[out.length - 1] != '\n') out.append('\n')
            if (pendingBlank && (out.length < 2 || out[out.length - 2] != '\n')) out.append('\n')
            pendingBlank = false
        }

        fun applyCodeSpans() {
            if (codeEnd <= codeStart) return
            val firstLine = out.substring(0, codeStart).count { it == '\n' }
            out.setSpan(CodeBlockSpan(st.codeBg, st.border, st.density, padV, rad, padL, firstLine, firstLine + codeLines - 1), codeStart, codeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.setSpan(TypefaceSpan(MONO), codeStart, codeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.setSpan(RelativeSizeSpan(0.86f), codeStart, codeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.setSpan(ForegroundColorSpan(st.text), codeStart, codeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (fenceChar != '\u0000') {
                val m = closeRe.find(line)
                if (m != null && m.groupValues[1][0] == fenceChar && m.groupValues[1].length >= fenceLen) {
                    applyCodeSpans()
                    fenceChar = '\u0000'; fenceLen = 0; codeLines = 0
                    i++
                    continue
                }
                if (codeLines > 0) out.append('\n')
                out.append(line)
                codeLines++
                codeEnd = out.length
                i++
                continue
            }
            val open = fenceRe.find(line)
            if (open != null) {
                nl()
                fenceChar = open.groupValues[1][0]
                fenceLen = open.groupValues[1].length
                codeStart = out.length; codeEnd = codeStart; codeLines = 0
                i++
                continue
            }
            if (line.isBlank()) {
                if (out.isNotEmpty()) {
                    if (out[out.length - 1] != '\n') out.append('\n')
                    pendingBlank = true
                }
                i++
                continue
            }
            val h = headingRe.find(line)
            if (h != null) {
                nl()
                val level = h.groupValues[1].length
                val a = out.length
                inline(h.groupValues[2], out, st, tb, bold = true, linkColor = st.accent)
                val b = out.length
                if (b > a) {
                    val scale = when (level) { 1 -> 1.45f; 2 -> 1.3f; 3 -> 1.16f; 4 -> 1.06f; 5 -> 1.0f; else -> 0.94f }
                    if (scale != 1f) out.setSpan(RelativeSizeSpan(scale), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                i++
                continue
            }
            if (hrRe.matches(line)) {
                nl()
                val a = out.length
                out.append("──────────────────────────────────────")
                out.setSpan(ForegroundColorSpan(st.muted), a, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                i++
                continue
            }
            if (line.contains('|') && i + 1 < lines.size && sepRe.matches(lines[i + 1])) {
                val header = tableCells(line)
                nl()
                for ((ci, cell) in header.withIndex()) {
                    if (ci > 0) appendSep(out, st, "  │  ")
                    inline(cell, out, st, tb, bold = true, linkColor = st.accent)
                }
                i += 2
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    val cells = tableCells(lines[i])
                    nl()
                    for ((ci, cell) in cells.withIndex()) {
                        if (ci > 0) appendSep(out, st, "  │  ")
                        inline(cell, out, st, tb, linkColor = st.accent)
                    }
                    i++
                }
                continue
            }
            val q = quoteRe.find(line)
            if (q != null) {
                nl()
                val a = out.length
                out.append("▎ ")
                out.setSpan(ForegroundColorSpan(st.muted), a, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                inline(q.groupValues[1], out, st, tb, color = st.muted, italic = true, linkColor = st.accent)
                i++
                continue
            }
            val b = bulletRe.find(line)
            if (b != null) {
                nl()
                val indent = b.groupValues[1].length
                val level = (indent / 2).coerceIn(0, 3)
                if (indent > 0) out.append("  ".repeat(level))
                var content = b.groupValues[2]
                val t = taskRe.find(content)
                val mark = if (t != null) {
                    content = t.groupValues[2]
                    if (t.groupValues[1].lowercase() == "x") "☑ " else "☐ "
                } else if (level == 0) "• " else "◦ "
                val ma = out.length
                out.append(mark)
                out.setSpan(ForegroundColorSpan(st.muted), ma, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                inline(content, out, st, tb, linkColor = st.accent)
                i++
                continue
            }
            val o = orderedRe.find(line)
            if (o != null) {
                nl()
                val indent = o.groupValues[1].length
                val level = (indent / 2).coerceIn(0, 3)
                if (indent > 0) out.append("  ".repeat(level))
                val ma = out.length
                out.append(o.groupValues[2]).append(". ")
                out.setSpan(ForegroundColorSpan(st.muted), ma, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                inline(o.groupValues[3], out, st, tb, linkColor = st.accent)
                i++
                continue
            }
            nl()
            inline(line, out, st, tb, linkColor = st.accent)
            i++
        }
        // 流式输出中途还没闭合的代码块：同样按代码块样式显示
        if (fenceChar != '\u0000') applyCodeSpans()
        return out
    }

    private fun hasSyntax(raw: String): Boolean =
        raw.indexOf('`') >= 0 || raw.indexOf('*') >= 0 || raw.indexOf('#') >= 0 || raw.indexOf('[') >= 0 ||
            raw.indexOf('~') >= 0 || raw.indexOf('|') >= 0 || raw.indexOf("http") >= 0 ||
            raw.indexOf('>') >= 0 || (raw.indexOf('\n') >= 0 && raw.indexOf('-') >= 0) ||
            (raw.indexOf('\n') >= 0 && raw.indexOf('_') >= 0)

    /** 行内解析的共享状态（目前无字段，保留以便扩展）。 */
    private class Refs

    private fun appendSep(out: SpannableStringBuilder, st: Style, sep: String) {
        val a = out.length
        out.append(sep)
        out.setSpan(ForegroundColorSpan(st.muted), a, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun tableCells(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length - 1)
        val cells = ArrayList<String>()
        val cur = StringBuilder()
        var inCode = false
        for (ch in s) {
            if (ch == '`') inCode = !inCode
            if (ch == '|' && !inCode) { cells.add(cur.toString().trim()); cur.setLength(0) } else cur.append(ch)
        }
        cells.add(cur.toString().trim())
        return cells
    }

    /** 嵌套强调用累积式 typeface，避免 StyleSpan 后写覆盖前写（粗体里套斜体）。 */
    private class EmphasisSpan(private val style: Int) : CharacterStyle() {
        override fun updateDrawState(ds: TextPaint) {
            val cur = ds.typeface ?: Typeface.DEFAULT
            ds.typeface = Typeface.create(cur, cur.style or style)
        }
    }

    private fun inline(
        src: String,
        out: SpannableStringBuilder,
        st: Style,
        tb: Refs,
        color: Int? = null,
        bold: Boolean = false,
        italic: Boolean = false,
        strike: Boolean = false,
        link: Boolean = false,
        linkColor: Int = 0,
        href: String = "",
    ) {
        val start = out.length
        var i = 0
        val n = src.length
        var noBold = false
        var noStar = false
        var noStrike = false
        var noBracket = false
        var noAngle = false
        while (i < n) {
            val c = src[i]
            when {
                c == '\\' && i + 1 < n && src[i + 1] in "\\`*_{}[]()#+-.!>~|" -> {
                    out.append(src[i + 1]); i += 2
                }
                c == '`' -> {
                    var k = i
                    while (k < n && src[k] == '`') k++
                    val run = k - i
                    var j = k
                    var found = -1
                    while (j < n) {
                        if (src[j] == '`') {
                            var e = j
                            while (e < n && src[e] == '`') e++
                            if (e - j >= run) { found = j; break }
                            j = e
                        } else j++
                    }
                    if (found >= 0) {
                        var content = src.substring(k, found)
                        if (content.length >= 2 && content.startsWith(" ") && content.endsWith(" ") && content.isNotBlank())
                            content = content.substring(1, content.length - 1)
                        val a = out.length
                        out.append(content)
                        val b = out.length
                        if (b > a) {
                            out.setSpan(TypefaceSpan(MONO), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            out.setSpan(RelativeSizeSpan(0.9f), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            out.setSpan(BackgroundColorSpan(st.codeBg), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        i = found + run
                    } else {
                        out.append(c); i++
                    }
                }
                c == '*' && i + 1 < n && src[i + 1] == '*' -> {
                    val j = if (noBold) -1 else src.indexOf("**", i + 2)
                    if (j > i + 2) {
                        inline(src.substring(i + 2, j), out, st, tb, color, bold = true, italic = italic, strike = strike, link = link, linkColor = linkColor, href = href)
                        i = j + 2
                    } else {
                        if (j < 0) noBold = true
                        out.append(c); i++
                    }
                }
                c == '*' -> {
                    val j = if (!noStar && i + 1 < n && !src[i + 1].isWhitespace()) findStarClose(src, i + 1) else -1
                    if (j > i + 1) {
                        inline(src.substring(i + 1, j), out, st, tb, color, bold = bold, italic = true, strike = strike, link = link, linkColor = linkColor, href = href)
                        i = j + 1
                    } else {
                        if (!noStar && i + 1 < n && !src[i + 1].isWhitespace() && j < 0) noStar = true
                        out.append(c); i++
                    }
                }
                c == '~' && i + 1 < n && src[i + 1] == '~' -> {
                    val j = if (noStrike) -1 else src.indexOf("~~", i + 2)
                    if (j > i + 2) {
                        inline(src.substring(i + 2, j), out, st, tb, color, bold, italic, strike = true, link = link, linkColor = linkColor, href = href)
                        i = j + 2
                    } else {
                        if (j < 0) noStrike = true
                        out.append(c); i++
                    }
                }
                c == '[' -> {
                    val rb = if (noBracket) -1 else src.indexOf(']', i + 1)
                    if (rb < 0) noBracket = true
                    if (rb > i + 1 && rb + 1 < n && src[rb + 1] == '(') {
                        val rp = src.indexOf(')', rb + 2)
                        if (rp > rb + 2) {
                            val label = src.substring(i + 1, rb)
                            val url = src.substring(rb + 2, rp).trim()
                            if (url.isNotEmpty()) {
                                inline(label.ifEmpty { url }, out, st, tb, color, bold, italic, strike, link = true, linkColor = linkColor, href = url)
                                i = rp + 1
                            } else {
                                out.append(c); i++
                            }
                        } else {
                            out.append(c); i++
                        }
                    } else {
                        out.append(c); i++
                    }
                }
                c == '<' -> {
                    val gt = if (noAngle) -1 else src.indexOf('>', i + 1)
                    if (gt < 0) noAngle = true
                    if (gt > i + 1) {
                        val inner = src.substring(i + 1, gt)
                        if (inner.startsWith("http://") || inner.startsWith("https://") || inner.startsWith("mailto:")) {
                            appendAutoLink(inner, out, st, tb, bold || italic, linkColor)
                            i = gt + 1
                        } else {
                            out.append(c); i++
                        }
                    } else {
                        out.append(c); i++
                    }
                }
                c == 'h' && (src.startsWith("http://", i) || src.startsWith("https://", i)) &&
                    (i == 0 || !src[i - 1].isLetterOrDigit()) -> {
                    var j = i
                    while (j < n && !src[j].isWhitespace() && src[j] !in "<)]，。；！？）】」") j++
                    while (j > i && src[j - 1] in ".,;:!?，。；：！？") j--
                    val url = src.substring(i, j)
                    appendAutoLink(url, out, st, tb, bold || italic, linkColor)
                    i = j
                }
                else -> {
                    out.append(c); i++
                }
            }
        }
        val end = out.length
        if (end <= start) return
        val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        val styleBits = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
        if (styleBits != 0) out.setSpan(EmphasisSpan(styleBits), start, end, flags)
        if (strike) out.setSpan(StrikethroughSpan(), start, end, flags)
        if (link) {
            val click = st.onLink
            if (click != null && href.isNotEmpty()) out.setSpan(MdLinkSpan(linkColor, href, click), start, end, flags)
            else {
                out.setSpan(ForegroundColorSpan(linkColor), start, end, flags)
                out.setSpan(UnderlineSpan(), start, end, flags)
            }
        } else if (color != null) {
            out.setSpan(ForegroundColorSpan(color), start, end, flags)
        }
    }

    private class MdLinkSpan(private val color: Int, private val url: String, private val onTap: (String) -> Unit) : android.text.style.ClickableSpan() {
        override fun onClick(widget: android.view.View) { onTap(url) }
        override fun updateDrawState(ds: TextPaint) {
            ds.color = color
            ds.isUnderlineText = true
        }
    }

    private fun appendAutoLink(url: String, out: SpannableStringBuilder, st: Style, tb: Refs, emphasize: Boolean, linkColor: Int) {
        val a = out.length
        out.append(url)
        val b = out.length
        val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        val click = st.onLink
        if (click != null) out.setSpan(MdLinkSpan(linkColor, url, click), a, b, flags)
        else {
            out.setSpan(ForegroundColorSpan(linkColor), a, b, flags)
            out.setSpan(UnderlineSpan(), a, b, flags)
        }
        if (emphasize) out.setSpan(EmphasisSpan(Typeface.BOLD or Typeface.ITALIC), a, b, flags)
    }

    /** 找单星号斜体的收尾：前一字符不是空白，且不是某个 `**` 的一部分。 */
    private fun findStarClose(s: String, from: Int): Int {
        var j = from
        while (j < s.length) {
            if (s[j] == '*' && j > 0 && !s[j - 1].isWhitespace() && s[j - 1] != '*') {
                if (j + 1 < s.length && s[j + 1] == '*') { j += 2; continue }
                return j
            }
            j++
        }
        return -1
    }

    /**
     * 围栏代码块：整行宽度的底色带（LineBackgroundSpan 能画到行尾，BackgroundColorSpan 只能盖住文字宽度），
     * 首尾行圆角，左侧留出内边距。
     */
    private class CodeBlockSpan(
        bg: Int,
        private val borderColor: Int,
        density: Float,
        private val padV: Float,
        private val rad: Float,
        private val padL: Int,
        private val firstLine: Int,
        private val lastLine: Int,
    ) : LineBackgroundSpan, LeadingMarginSpan {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = borderColor
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }

        override fun getLeadingMargin(first: Boolean): Int = padL

        override fun drawLeadingMargin(
            c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
            text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout,
        ) {}

        override fun drawBackground(
            c: Canvas, p: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
            text: CharSequence, start: Int, end: Int, lnum: Int,
        ) {
            val first = lnum == firstLine
            val last = lnum == lastLine
            val l = left.toFloat()
            val r = right.toFloat()
            // 相邻行之间多盖 0.5px，避免行距把底色带切成一段段
            val t = if (first) top - padV else top - 0.5f
            val b = if (last) bottom + padV else bottom + 0.5f
            when {
                first && last -> {
                    c.drawRoundRect(l, t, r, b, rad, rad, paint)
                    if (borderColor != 0) c.drawRoundRect(l + 0.5f, t + 0.5f, r - 0.5f, b - 0.5f, rad, rad, strokePaint)
                }
                first -> {
                    c.drawRoundRect(l, t, r, b, rad, rad, paint)
                    c.drawRect(l, bottom - rad, r, b, paint)
                    if (borderColor != 0) {
                        c.drawLine(l + rad, t + 0.5f, r - rad, t + 0.5f, strokePaint)
                        c.drawLine(l + 0.5f, t + rad, l + 0.5f, b, strokePaint)
                        c.drawLine(r - 0.5f, t + rad, r - 0.5f, b, strokePaint)
                    }
                }
                last -> {
                    c.drawRoundRect(l, t, r, b, rad, rad, paint)
                    c.drawRect(l, t, r, top + rad, paint)
                    if (borderColor != 0) {
                        c.drawLine(l + rad, b - 0.5f, r - rad, b - 0.5f, strokePaint)
                        c.drawLine(l + 0.5f, t, l + 0.5f, b - rad, strokePaint)
                        c.drawLine(r - 0.5f, t, r - 0.5f, b - rad, strokePaint)
                    }
                }
                else -> {
                    c.drawRect(l, t, r, b, paint)
                    if (borderColor != 0) {
                        c.drawLine(l + 0.5f, t, l + 0.5f, b, strokePaint)
                        c.drawLine(r - 0.5f, t, r - 0.5f, b, strokePaint)
                    }
                }
            }
        }
    }
}
