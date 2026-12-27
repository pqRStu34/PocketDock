package dev.pocketdock.templates

import dev.pocketdock.data.model.BindScope
import dev.pocketdock.data.model.PortForwardRule

data class DetectedPort(
    val hostPort: Int,
    val suggestedHostPort: Int,
    val guestPort: Int,
    val protocol: String,
    val remappedFromPrivileged: Boolean
)

/**
 * Lightweight parser for docker-compose.yml that discovers published ports and
 * ${ENV_VAR} placeholders without bundling a heavy YAML library.
 */
object ComposePortParser {
    private val shortPortRegex = Regex(
        """^\s*-\s*["']?(?:[\d.]+:)?(\d{1,5}):(\d{1,5})(?:/(tcp|udp))?["']?\s*(?:#.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val envVarRegex = Regex("""\$\{([A-Z_][A-Z0-9_]*)(?::-[^\}]*)?\}""")

    fun suggestSafeHostPort(hostPort: Int): Int {
        return when (hostPort) {
            80 -> 8080
            443 -> 8443
            in 1..1023 -> hostPort + 8000
            else -> hostPort
        }
    }

    fun detectPorts(composeYaml: String): List<DetectedPort> {
        val result = mutableListOf<DetectedPort>()
        var inPortsBlock = false
        var portsIndent = -1
        var longTarget: Int? = null
        var longPublished: Int? = null
        var longProtocol = "tcp"

        fun flushLong() {
            val t = longTarget
            val p = longPublished
            if (t != null && p != null && t in 1..65535 && p in 1..65535) {
                val safe = suggestSafeHostPort(p)
                result += DetectedPort(
                    hostPort = p,
                    suggestedHostPort = safe,
                    guestPort = t,
                    protocol = longProtocol,
                    remappedFromPrivileged = safe != p
                )
            }
            longTarget = null
            longPublished = null
            longProtocol = "tcp"
        }

        for (rawLine in composeYaml.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)

            if (trimmed == "ports:") {
                flushLong()
                inPortsBlock = true
                portsIndent = indent
                continue
            }

            if (!inPortsBlock) continue
            if (indent <= portsIndent) {
                flushLong()
                inPortsBlock = false
                continue
            }

            val shortMatch = shortPortRegex.matchEntire(rawLine)
            if (shortMatch != null) {
                flushLong()
                val h = shortMatch.groupValues[1].toIntOrNull() ?: continue
                val g = shortMatch.groupValues[2].toIntOrNull() ?: continue
                val proto = shortMatch.groupValues[3].ifBlank { "tcp" }.lowercase()
                if (h in 1..65535 && g in 1..65535) {
                    val safe = suggestSafeHostPort(h)
                    result += DetectedPort(
                        hostPort = h,
                        suggestedHostPort = safe,
                        guestPort = g,
                        protocol = proto,
                        remappedFromPrivileged = safe != h
                    )
                }
                continue
            }

            // Long-syntax port entry handling: - target: 80 / published: 8080 / protocol: tcp
            if (trimmed.startsWith("- target:")) {
                flushLong()
                longTarget = trimmed.removePrefix("- target:").trim().trim('"', '\'').toIntOrNull()
            } else if (trimmed.startsWith("target:")) {
                longTarget = trimmed.removePrefix("target:").trim().trim('"', '\'').toIntOrNull()
            } else if (trimmed.startsWith("published:")) {
                longPublished = trimmed.removePrefix("published:").trim().trim('"', '\'').toIntOrNull()
            } else if (trimmed.startsWith("protocol:")) {
                longProtocol = trimmed.removePrefix("protocol:").trim().trim('"', '\'').lowercase()
            }
        }
        flushLong()
        return result.distinctBy { "${it.protocol}:${it.suggestedHostPort}:${it.guestPort}" }
    }

    fun extractEnvPlaceholders(composeYaml: String): List<String> {
        return envVarRegex.findAll(composeYaml)
            .map { it.groupValues[1] }
            .distinct()
            .sorted()
            .toList()
    }

    fun toPortForwardRules(owner: String, composeYaml: String, scope: BindScope = BindScope.LOCALHOST): List<PortForwardRule> {
        return detectPorts(composeYaml).map { p ->
            PortForwardRule(
                id = "$owner-${p.protocol}-${p.suggestedHostPort}",
                owner = owner,
                protocol = p.protocol,
                hostPort = p.suggestedHostPort,
                guestPort = p.guestPort,
                bindScope = scope,
                enabled = true
            )
        }
    }
}
