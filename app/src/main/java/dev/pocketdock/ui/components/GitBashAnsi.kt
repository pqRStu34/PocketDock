package dev.pocketdock.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle

/**
 * Git Bash-style colorizer supporting real ANSI SGR escape sequences plus
 * semantic highlighting for PocketDock prompts, status tags, flags, and paths.
 */
object GitBashAnsi {
    val Green = Color(0xFF3FB950)
    val Cyan = Color(0xFF58A6FF)
    val Purple = Color(0xFFBC8CFF)
    val Yellow = Color(0xFFD29922)
    val Red = Color(0xFFF85149) // Reserved strictly for errors
    val Gray = Color(0xFF8B949E)
    val White = Color(0xFFE6EDF3)

    // Fluorescent symbol colors (high visibility on #0D1117, never red)
    val NeonGreen = Color(0xFF39FF14)   // , ;
    val NeonCyan = Color(0xFF00F0FF)    // ( ) [ ] { }
    val NeonYellow = Color(0xFFFFE600)  // " ' `
    val NeonAqua = Color(0xFF00F5D4)    // : ? !
    val NeonViolet = Color(0xFFD07BFF)  // | & > < =
    val NeonSky = Color(0xFF7CE8FF)     // $ @ / \
    val NeonAmber = Color(0xFFFFC857)   // + * % ~ ^ -

    private val sgrRegex = Regex("""\u001B\[([0-9;]*)m""")
    private val otherEscapeRegex = Regex("""\u001B\[[0-?]*[ -/]*[@-ln-z~]""")
    private val promptMarkerRegex = Regex("""^@@PROMPT:([^:]+):(.*)$""")

    fun symbolColor(ch: Char): Color? = when (ch) {
        ',', ';' -> NeonGreen
        '(', ')', '[', ']', '{', '}' -> NeonCyan
        '"', '\'', '`' -> NeonYellow
        ':', '?', '!' -> NeonAqua
        '|', '&', '>', '<', '=' -> NeonViolet
        '$', '@', '/', '\\' -> NeonSky
        '+', '*', '%', '~', '^', '#' -> NeonAmber
        else -> null
    }

    fun isBoldSymbol(ch: Char): Boolean = when (ch) {
        ',', ';', '|', '&', '(', ')', '[', ']', '{', '}', '=', '"', '\'' -> true
        else -> false
    }

    fun appendWithFluorescentSymbols(
        builder: AnnotatedString.Builder,
        text: String,
        baseColor: Color = White,
        baseWeight: FontWeight = FontWeight.Normal
    ) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val sc = symbolColor(ch)
            if (sc != null) {
                builder.withStyle(
                    SpanStyle(
                        color = sc,
                        fontWeight = if (isBoldSymbol(ch)) FontWeight.Bold else baseWeight
                    )
                ) {
                    append(ch)
                }
                i++
            } else {
                val start = i
                i++
                while (i < text.length && symbolColor(text[i]) == null) {
                    i++
                }
                builder.withStyle(SpanStyle(color = baseColor, fontWeight = baseWeight)) {
                    append(text.substring(start, i))
                }
            }
        }
    }

    fun highlightSymbols(text: String, baseColor: Color = White): AnnotatedString = buildAnnotatedString {
        appendWithFluorescentSymbols(this, text, baseColor)
    }

    fun symbolVisualTransformation(baseColor: Color = White): androidx.compose.ui.text.input.VisualTransformation =
        androidx.compose.ui.text.input.VisualTransformation { text ->
            androidx.compose.ui.text.input.TransformedText(
                highlightSymbols(text.text, baseColor),
                androidx.compose.ui.text.input.OffsetMapping.Identity
            )
        }

    fun formatLines(lines: List<String>): AnnotatedString = buildAnnotatedString {
        lines.forEachIndexed { idx, line ->
            if (idx > 0) append('\n')
            append(formatLine(line))
        }
    }

    fun formatLine(rawLine: String): AnnotatedString {
        // Structured Git Bash prompt emitted by TerminalScreen / LocalTerminalSession:
        // @@PROMPT:<ENV>:<PATH>
        val promptMatch = promptMarkerRegex.matchEntire(rawLine)
        if (promptMatch != null) {
            val env = promptMatch.groupValues[1]
            val path = promptMatch.groupValues[2]
            return buildAnnotatedString {
                withStyle(SpanStyle(color = Green, fontWeight = FontWeight.Bold)) { append("pocketdock") }
                withStyle(SpanStyle(color = NeonSky, fontWeight = FontWeight.Bold)) { append("@") }
                withStyle(SpanStyle(color = Green, fontWeight = FontWeight.Bold)) { append("android") }
                append(" ")
                withStyle(SpanStyle(color = Purple, fontWeight = FontWeight.Bold)) { append(env) }
                append(" ")
                appendWithFluorescentSymbols(this, path, Yellow, FontWeight.Bold)
            }
        }

        // If line contains real ANSI SGR codes, parse and render them faithfully.
        if (rawLine.contains('\u001B')) {
            return parseAnsi(rawLine)
        }

        // Semantic Git Bash coloring for plain PocketDock / shell lines
        val trimmed = rawLine.trimStart()
        return when {
            trimmed.startsWith("$ ") -> buildAnnotatedString {
                withStyle(SpanStyle(color = NeonSky, fontWeight = FontWeight.Bold)) { append("$") }
                append(" ")
                val cmdPart = rawLine.substringAfter("$ ")
                val parts = cmdPart.split(" ")
                parts.forEachIndexed { idx, tok ->
                    if (idx > 0) append(" ")
                    val color = when {
                        idx == 0 -> Cyan
                        tok.startsWith("-") -> Yellow
                        tok.startsWith("http://") || tok.startsWith("https://") -> Green
                        tok.startsWith("/") || tok.contains("/") -> Purple
                        else -> White
                    }
                    val weight = if (idx == 0) FontWeight.SemiBold else FontWeight.Normal
                    appendWithFluorescentSymbols(this, tok, color, weight)
                }
            }
            trimmed.startsWith("[OK]") || trimmed.startsWith("OK:") || trimmed == "Done." || trimmed == "Connected." ->
                buildAnnotatedString { appendWithFluorescentSymbols(this, rawLine, Green, FontWeight.SemiBold) }
            // Red is strictly reserved for error lines.
            trimmed.startsWith("[ERR]") || trimmed.startsWith("[ABORT]") || trimmed.startsWith("ERROR:") ||
                trimmed.startsWith("MISMATCH:") || trimmed.startsWith("Failed") || trimmed.startsWith("Traceback") ->
                single(rawLine, Red, FontWeight.SemiBold)
            trimmed.startsWith("[WARN]") || trimmed.startsWith("WARN:") || trimmed.startsWith("^C") ->
                buildAnnotatedString { appendWithFluorescentSymbols(this, rawLine, Yellow, FontWeight.SemiBold) }
            trimmed.startsWith("[pb]") -> colorizeTagPrefix(rawLine, "[pb]", NeonGreen)
            trimmed.startsWith("[tg]") -> colorizeTagPrefix(rawLine, "[tg]", NeonCyan)
            trimmed.startsWith("[sync]") -> colorizeTagPrefix(rawLine, "[sync]", NeonViolet)
            trimmed.startsWith("[db]") -> colorizeTagPrefix(rawLine, "[db]", NeonViolet)
            trimmed.startsWith("[mal") && trimmed.contains("]") -> {
                val tag = trimmed.substringBefore("]") + "]"
                colorizeTagPrefix(rawLine, tag, Yellow)
            }
            trimmed.startsWith("== ") ->
                buildAnnotatedString { appendWithFluorescentSymbols(this, rawLine, Cyan, FontWeight.Bold) }
            trimmed.startsWith("  ") && trimmed.contains("  ") && trimmed.substringBefore(" ").all { it.isLetterOrDigit() || it == '-' || it == '_' || it == ':' } -> {
                colorizeKeyValueOrHelp(rawLine)
            }
            else -> buildAnnotatedString {
                appendWithFluorescentSymbols(this, rawLine, White)
            }
        }
    }

    private fun colorizeTagPrefix(rawLine: String, tag: String, tagColor: Color): AnnotatedString = buildAnnotatedString {
        val idx = rawLine.indexOf(tag)
        if (idx < 0) {
            appendWithFluorescentSymbols(this, rawLine, White)
            return@buildAnnotatedString
        }
        if (idx > 0) appendWithFluorescentSymbols(this, rawLine.substring(0, idx), White)
        if (tag.startsWith("[") && tag.endsWith("]")) {
            withStyle(SpanStyle(color = NeonCyan, fontWeight = FontWeight.Bold)) { append("[") }
            withStyle(SpanStyle(color = tagColor, fontWeight = FontWeight.SemiBold)) {
                append(tag.substring(1, tag.length - 1))
            }
            withStyle(SpanStyle(color = NeonCyan, fontWeight = FontWeight.Bold)) { append("]") }
        } else {
            withStyle(SpanStyle(color = tagColor, fontWeight = FontWeight.SemiBold)) { append(tag) }
        }
        appendWithFluorescentSymbols(this, rawLine.substring(idx + tag.length), White)
    }

    private fun colorizeKeyValueOrHelp(line: String): AnnotatedString = buildAnnotatedString {
        val leading = line.takeWhile { it == ' ' }
        val rest = line.drop(leading.length)
        val sepIdx = rest.indexOf("  ")
        if (sepIdx <= 0) {
            appendWithFluorescentSymbols(this, line, White)
            return@buildAnnotatedString
        }
        val key = rest.substring(0, sepIdx)
        val valuePart = rest.substring(sepIdx)
        val valTrim = valuePart.trim()
        val valColor = when {
            valTrim.startsWith("OK") || valTrim == "true" || valTrim.contains("ready", true) -> Green
            valTrim.startsWith("MISSING") || valTrim == "false" || valTrim.startsWith("ERR") -> Red
            valTrim.startsWith("/") -> Purple
            valTrim.startsWith("http") -> Cyan
            else -> Gray
        }
        append(leading)
        appendWithFluorescentSymbols(this, key, Cyan, FontWeight.Medium)
        appendWithFluorescentSymbols(this, valuePart, valColor)
    }

    fun parseAnsi(input: String): AnnotatedString {
        val cleaned = input.replace(otherEscapeRegex, "")
        return buildAnnotatedString {
            var color = White
            var bold = false
            var lastIdx = 0
            for (match in sgrRegex.findAll(cleaned)) {
                if (match.range.first > lastIdx) {
                    withStyle(SpanStyle(color = color, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)) {
                        append(cleaned.substring(lastIdx, match.range.first))
                    }
                }
                val codes = match.groupValues[1].split(";").mapNotNull { it.toIntOrNull() }
                if (codes.isEmpty()) {
                    color = White; bold = false
                } else {
                    for (c in codes) {
                        when (c) {
                            0 -> { color = White; bold = false }
                            1 -> bold = true
                            22 -> bold = false
                            30 -> color = Gray
                            31, 91 -> color = Red
                            32, 92 -> color = Green
                            33, 93 -> color = Yellow
                            34, 94 -> color = Cyan
                            35, 95 -> color = Purple
                            36, 96 -> color = Color(0xFF39C5CF)
                            37, 97 -> color = White
                            90 -> color = Gray
                        }
                    }
                }
                lastIdx = match.range.last + 1
            }
            if (lastIdx < cleaned.length) {
                withStyle(SpanStyle(color = color, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)) {
                    append(cleaned.substring(lastIdx))
                }
            }
        }
    }

    private fun single(text: String, color: Color, weight: FontWeight = FontWeight.Normal): AnnotatedString =
        buildAnnotatedString {
            withStyle(SpanStyle(color = color, fontWeight = weight)) { append(text) }
        }
}
