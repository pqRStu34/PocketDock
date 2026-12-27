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
    val Red = Color(0xFFF85149)
    val Gray = Color(0xFF8B949E)
    val White = Color(0xFFE6EDF3)

    private val sgrRegex = Regex("""\u001B\[([0-9;]*)m""")
    private val otherEscapeRegex = Regex("""\u001B\[[0-?]*[ -/]*[@-ln-z~]""")
    private val promptMarkerRegex = Regex("""^@@PROMPT:([^:]+):(.*)$""")

    fun formatLine(rawLine: String): AnnotatedString {
        // Structured Git Bash prompt emitted by TerminalScreen / LocalTerminalSession:
        // @@PROMPT:<ENV>:<PATH>
        val promptMatch = promptMarkerRegex.matchEntire(rawLine)
        if (promptMatch != null) {
            val env = promptMatch.groupValues[1]
            val path = promptMatch.groupValues[2]
            return buildAnnotatedString {
                withStyle(SpanStyle(color = Green, fontWeight = FontWeight.Bold)) { append("pocketdock@android") }
                append(" ")
                withStyle(SpanStyle(color = Purple, fontWeight = FontWeight.Bold)) { append(env) }
                append(" ")
                withStyle(SpanStyle(color = Yellow, fontWeight = FontWeight.Bold)) { append(path) }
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
                withStyle(SpanStyle(color = White, fontWeight = FontWeight.Bold)) { append("$ ") }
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
                    withStyle(SpanStyle(color = color, fontWeight = if (idx == 0) FontWeight.SemiBold else FontWeight.Normal)) {
                        append(tok)
                    }
                }
            }
            trimmed.startsWith("[OK]") || trimmed.startsWith("OK:") || trimmed == "Done." || trimmed == "Connected." ->
                single(rawLine, Green, FontWeight.SemiBold)
            trimmed.startsWith("[ERR]") || trimmed.startsWith("ERROR:") || trimmed.startsWith("MISMATCH:") || trimmed.startsWith("Failed") ->
                single(rawLine, Red, FontWeight.SemiBold)
            trimmed.startsWith("[WARN]") || trimmed.startsWith("WARN:") || trimmed.startsWith("^C") ->
                single(rawLine, Yellow, FontWeight.SemiBold)
            trimmed.startsWith("== ") ->
                single(rawLine, Cyan, FontWeight.Bold)
            trimmed.startsWith("  ") && trimmed.contains("  ") && trimmed.substringBefore(" ").all { it.isLetterOrDigit() || it == '-' || it == '_' || it == ':' } -> {
                colorizeKeyValueOrHelp(rawLine)
            }
            else -> single(rawLine, White)
        }
    }

    private fun colorizeKeyValueOrHelp(line: String): AnnotatedString = buildAnnotatedString {
        val leading = line.takeWhile { it == ' ' }
        val rest = line.drop(leading.length)
        val sepIdx = rest.indexOf("  ")
        if (sepIdx <= 0) {
            withStyle(SpanStyle(color = White)) { append(line) }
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
        withStyle(SpanStyle(color = Cyan, fontWeight = FontWeight.Medium)) { append(key) }
        withStyle(SpanStyle(color = valColor)) { append(valuePart) }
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
