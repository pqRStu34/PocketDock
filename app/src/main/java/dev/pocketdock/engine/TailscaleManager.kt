package dev.pocketdock.engine

import dev.pocketdock.data.model.TailscaleStatus
import dev.pocketdock.data.remote.AgentApiClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Manages Tailscale + Tailscale Funnel (HTTPS) inside the Alpine VM over the existing
 * agent exec endpoint (no guest-agent rebuild or /dev/net/tun required).
 */
object TailscaleManager {
    private val json = Json { ignoreUnknownKeys = true }
    private val authUrlRegex = Regex("""https://login\.tailscale\.com/a/[A-Za-z0-9_-]+""")
    private val funnelPortRegex = Regex("""(?:127\.0\.0\.1|localhost):(\d{2,5})""")
    private val tsNetRegex = Regex("""https://[A-Za-z0-9.-]+\.ts\.net""")

    /** Fixes /etc/resolv.conf only when QEMU's flaky 10.0.2.3 proxy is listed first. */
    fun ensureDnsScript(): String = """
        first=$(grep -m1 '^nameserver ' /etc/resolv.conf 2>/dev/null | awk '{print $2}')
        if [ -z "${'$'}first" ] || [ "${'$'}first" = "10.0.2.3" ]; then
            printf 'options use-vc attempts:3 timeout:2\nnameserver 1.1.1.1\nnameserver 8.8.8.8\nnameserver 10.0.2.3\n' > /etc/resolv.conf
            echo "DNS_UPDATED"
        else
            echo "DNS_OK"
        fi
    """.trimIndent()

    suspend fun probeStatus(apiClient: AgentApiClient): Result<TailscaleStatus> {
        val script = """
            export PATH="/usr/local/bin:/usr/sbin:/sbin:${'$'}PATH"
            if command -v tailscale >/dev/null 2>&1; then
                echo "PD_INSTALLED=1"
                echo "PD_VER=$(tailscale version 2>/dev/null | head -n1 | tr -d '\r')"
            else
                echo "PD_INSTALLED=0"
                exit 0
            fi
            if pgrep -x tailscaled >/dev/null 2>&1 || [ -S /run/tailscale/tailscaled.sock ] || [ -S /var/run/tailscale/tailscaled.sock ]; then
                echo "PD_DAEMON=1"
            else
                echo "PD_DAEMON=0"
                exit 0
            fi
            echo "PD_STATUS_START"
            tailscale status --json 2>/dev/null || true
            echo ""
            echo "PD_STATUS_END"
            echo "PD_FUNNEL_START"
            tailscale funnel status 2>/dev/null || true
            echo ""
            echo "PD_FUNNEL_END"
        """.trimIndent()

        return apiClient.execTerminalCommand(null, script).map { (out, _) ->
            parseProbeOutput(out)
        }
    }

    private fun parseProbeOutput(out: String): TailscaleStatus {
        val installed = out.contains("PD_INSTALLED=1")
        if (!installed) {
            return TailscaleStatus(checked = true, installed = false, message = "Not installed in VM")
        }
        val version = out.lineSequence()
            .firstOrNull { it.startsWith("PD_VER=") }
            ?.removePrefix("PD_VER=")
            ?.trim()
            .orEmpty()
        val daemonRunning = out.contains("PD_DAEMON=1")
        if (!daemonRunning) {
            return TailscaleStatus(
                checked = true,
                installed = true,
                daemonRunning = false,
                backendState = "Stopped",
                version = version,
                message = "Daemon stopped"
            )
        }

        val statusJson = out.substringAfter("PD_STATUS_START", "")
            .substringBefore("PD_STATUS_END", "")
            .trim()
        val funnelRaw = out.substringAfter("PD_FUNNEL_START", "")
            .substringBefore("PD_FUNNEL_END", "")
            .trim()

        var backendState = "Stopped"
        var dnsName = ""
        var authUrl = ""

        if (statusJson.startsWith("{")) {
            runCatching {
                val root = json.decodeFromString<JsonObject>(statusJson)
                backendState = root["BackendState"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Stopped" }
                authUrl = root["AuthURL"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val selfObj = root["Self"] as? JsonObject
                dnsName = selfObj?.get("DNSName")?.jsonPrimitive?.contentOrNull.orEmpty().trimEnd('.')
            }
        }

        val funnelEnabled = funnelRaw.contains("Funnel on", ignoreCase = true) ||
            funnelRaw.contains(".ts.net", ignoreCase = true)
        val funnelPort = if (funnelEnabled) {
            funnelPortRegex.find(funnelRaw)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } else null
        val funnelUrl = when {
            !funnelEnabled -> ""
            tsNetRegex.containsMatchIn(funnelRaw) -> tsNetRegex.find(funnelRaw)?.value.orEmpty()
            dnsName.isNotBlank() -> "https://$dnsName"
            else -> ""
        }

        val msg = when {
            funnelUrl.isNotBlank() -> "HTTPS Funnel active"
            backendState.equals("Running", ignoreCase = true) -> "Connected — ready to enable Funnel"
            backendState.equals("NeedsLogin", ignoreCase = true) -> "Sign in required"
            else -> backendState
        }

        return TailscaleStatus(
            checked = true,
            installed = true,
            daemonRunning = true,
            backendState = backendState,
            dnsName = dnsName,
            authUrl = authUrl,
            funnelPort = funnelPort,
            funnelUrl = funnelUrl,
            version = version,
            message = msg
        )
    }

    fun installScript(): String = """
        set -e
        export PATH="/usr/local/bin:/usr/sbin:/sbin:${'$'}PATH"
        ${ensureDnsScript()}
        if command -v tailscale >/dev/null 2>&1; then
            echo "Tailscale already installed: $(tailscale version | head -n1)"
            exit 0
        fi
        echo "Trying Alpine package repo..."
        if apk add --no-cache tailscale 2>&1; then
            echo "Installed via apk: $(tailscale version | head -n1)"
            exit 0
        fi
        echo "apk install unavailable — installing official arm64 static binary over IPv4..."
        command -v curl >/dev/null 2>&1 || apk add --no-cache curl ca-certificates tar
        PKG=$(curl -4 -fsSL "https://pkgs.tailscale.com/stable/?mode=json" | tr -d '\n\r ' | sed -n 's/.*"Tarballs":{[^}]*"arm64":"\([^"]*\)".*/\1/p')
        if [ -z "${'$'}PKG" ]; then
            echo "ERROR: Could not resolve Tailscale arm64 tarball URL"
            exit 1
        fi
        echo "Downloading https://pkgs.tailscale.com/stable/${'$'}PKG ..."
        rm -rf /tmp/ts_install && mkdir -p /tmp/ts_install
        curl -4 -fsSL "https://pkgs.tailscale.com/stable/${'$'}PKG" | tar -xz -C /tmp/ts_install
        cp /tmp/ts_install/tailscale_*/tailscale /usr/local/bin/tailscale
        cp /tmp/ts_install/tailscale_*/tailscaled /usr/local/bin/tailscaled
        chmod +x /usr/local/bin/tailscale /usr/local/bin/tailscaled
        rm -rf /tmp/ts_install
        echo "Installed static binary: $(/usr/local/bin/tailscale version | head -n1)"
    """.trimIndent()

    private fun ensureDaemonSnippet(): String = """
        export PATH="/usr/local/bin:/usr/sbin:/sbin:${'$'}PATH"
        mkdir -p /var/lib/tailscale /run/tailscale
        if pgrep -x tailscaled >/dev/null 2>&1; then
            echo "tailscaled already running"
        else
            # Use userspace-networking so it works cleanly inside QEMU without /dev/net/tun issues.
            setsid tailscaled \
                --tun=userspace-networking \
                --state=/var/lib/tailscale/tailscaled.state \
                --socket=/run/tailscale/tailscaled.sock \
                </dev/null >/var/log/tailscaled.log 2>&1 &
            sleep 2
            if pgrep -x tailscaled >/dev/null 2>&1; then
                echo "tailscaled started (userspace-networking)"
            else
                echo "ERROR: tailscaled failed to start. Log:"
                tail -n 20 /var/log/tailscaled.log 2>/dev/null || true
                exit 1
            fi
        fi
    """.trimIndent()

    fun startDaemonScript(): String = ensureDaemonSnippet()

    fun stopDaemonScript(): String = """
        export PATH="/usr/local/bin:/usr/sbin:/sbin:${'$'}PATH"
        tailscale funnel reset >/dev/null 2>&1 || true
        pkill -x tailscaled >/dev/null 2>&1 || true
        sleep 1
        rm -f /run/tailscale/tailscaled.sock
        echo "tailscaled stopped"
    """.trimIndent()

    fun loginScript(authKey: String): String {
        val trimmed = authKey.trim()
        return if (trimmed.isNotEmpty()) {
            val escaped = shellSingleQuote(trimmed)
            """
                ${ensureDaemonSnippet()}
                tailscale up --hostname=pocketdock --authkey=$escaped --timeout=30s 2>&1
            """.trimIndent()
        } else {
            """
                ${ensureDaemonSnippet()}
                echo "Requesting login URL..."
                # Start login in background so HTTP exec returns the auth URL immediately instead of blocking.
                rm -f /tmp/ts_login.log
                setsid tailscale up --hostname=pocketdock </dev/null >/tmp/ts_login.log 2>&1 &
                i=0
                while [ "${'$'}i" -lt 15 ]; do
                    sleep 1
                    if grep -q "https://login.tailscale.com/" /tmp/ts_login.log 2>/dev/null; then
                        cat /tmp/ts_login.log
                        exit 0
                    fi
                    if tailscale status --json 2>/dev/null | grep -q '"BackendState": *"Running"'; then
                        echo "Already connected to Tailscale."
                        exit 0
                    fi
                    i=$((i + 1))
                done
                cat /tmp/ts_login.log 2>/dev/null || echo "Still waiting — tap Recheck in a few seconds."
            """.trimIndent()
        }
    }

    fun enableFunnelScript(port: Int): String = """
        export PATH="/usr/local/bin:/usr/sbin:/sbin:${'$'}PATH"
        if ! pgrep -x tailscaled >/dev/null 2>&1; then
            echo "ERROR: Start Tailscale daemon first."
            exit 1
        fi
        echo "Enabling HTTPS Funnel for local port $port ..."
        tailscale funnel --bg $port 2>&1
        RC=${'$'}?
        echo "---"
        tailscale funnel status 2>&1 || true
        exit ${'$'}RC
    """.trimIndent()

    fun disableFunnelScript(): String = """
        export PATH="/usr/local/bin:/usr/sbin:/sbin:${'$'}PATH"
        tailscale funnel reset 2>&1
        echo "Funnel disabled."
    """.trimIndent()

    fun logoutScript(): String = """
        export PATH="/usr/local/bin:/usr/sbin:/sbin:${'$'}PATH"
        tailscale funnel reset >/dev/null 2>&1 || true
        tailscale logout 2>&1 || true
        echo "Logged out of Tailscale."
    """.trimIndent()

    fun extractAuthUrl(output: String): String =
        authUrlRegex.find(output)?.value.orEmpty()

    private fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"
}
