package dev.pocketdock

import dev.pocketdock.data.model.BindScope
import dev.pocketdock.data.model.PortForwardRule
import dev.pocketdock.engine.PortForwardManager
import dev.pocketdock.engine.QmpClient
import dev.pocketdock.engine.VmManager
import dev.pocketdock.engine.VmPaths
import dev.pocketdock.data.model.VmConfig
import dev.pocketdock.templates.BuiltInTemplates
import dev.pocketdock.templates.ComposePortParser
import dev.pocketdock.templates.SupabaseJwtGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class CoreEngineTest {

    @Test
    fun qmpFormatsLocalhostAndLanForwards() {
        assertEquals(
            "hostfwd_add tcp:127.0.0.1:8090-:8090",
            QmpClient.formatHostFwdAdd("127.0.0.1", 8090, 8090)
        )
        assertEquals(
            "hostfwd_add tcp:0.0.0.0:3000-:3000",
            QmpClient.formatHostFwdAdd("0.0.0.0", 3000, 3000)
        )
        assertEquals(
            "hostfwd_remove udp:0.0.0.0:5353",
            QmpClient.formatHostFwdRemove("0.0.0.0", 5353, "udp")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun qmpRejectsPrivilegedHostPort() {
        QmpClient.formatHostFwdAdd("127.0.0.1", 80, 80)
    }

    @Test(expected = IllegalArgumentException::class)
    fun qmpRejectsControlPortOverride() {
        QmpClient.formatHostFwdAdd("0.0.0.0", QmpClient.CONTROL_PORT, 7080)
    }

    @Test
    fun portForwardDiffHandlesScopeChangeAndFiltersControlPort() {
        val current = listOf(
            PortForwardRule("pb", "pocketbase", "tcp", 8090, 8090, BindScope.LOCALHOST, true)
        )
        val desired = listOf(
            PortForwardRule("pb", "pocketbase", "tcp", 8090, 8090, BindScope.LAN, true),
            PortForwardRule("bad-priv", "nginx", "tcp", 80, 80, BindScope.LOCALHOST, true),
            PortForwardRule("bad-ctrl", "agent", "tcp", 7080, 7080, BindScope.LAN, true)
        )
        val diff = PortForwardManager.computeDiff(current, desired)
        assertEquals(1, diff.toRemove.size)
        assertEquals(BindScope.LOCALHOST, diff.toRemove.first().bindScope)
        assertEquals(1, diff.toAdd.size)
        assertEquals(BindScope.LAN, diff.toAdd.first().bindScope)
    }

    @Test
    fun composePortParserHandlesShortLongAndPrivilegedPorts() {
        val yaml = """
            services:
              web:
                image: nginx:alpine
                ports:
                  - "80:80"
                  - "127.0.0.1:8090:8090/tcp"
                  - target: 443
                    published: 443
                    protocol: tcp
                environment:
                  API_KEY: "${'$'}{API_KEY}"
                  DB_HOST: "${'$'}{DB_HOST:-db}"
        """.trimIndent()

        val ports = ComposePortParser.detectPorts(yaml)
        assertEquals(3, ports.size)
        assertTrue(ports.any { it.hostPort == 80 && it.suggestedHostPort == 8080 && it.remappedFromPrivileged })
        assertTrue(ports.any { it.hostPort == 8090 && it.suggestedHostPort == 8090 && !it.remappedFromPrivileged })
        assertTrue(ports.any { it.hostPort == 443 && it.suggestedHostPort == 8443 && it.remappedFromPrivileged })

        val envs = ComposePortParser.extractEnvPlaceholders(yaml)
        assertEquals(listOf("API_KEY", "DB_HOST"), envs)
    }

    @Test
    fun supabaseJwtGeneratorProducesValidThreePartHs256Token() {
        val secret = SupabaseJwtGenerator.randomHex(24)
        val jwt = SupabaseJwtGenerator.generateRoleJwt(secret, "anon", issuedAtSec = 1700000000L)
        val parts = jwt.split(".")
        assertEquals(3, parts.size)
        val header = String(Base64.getUrlDecoder().decode(parts[0]))
        val payload = String(Base64.getUrlDecoder().decode(parts[1]))
        assertTrue(header.contains("\"HS256\""))
        assertTrue(payload.contains("\"role\":\"anon\""))
        assertTrue(payload.contains("\"iss\":\"supabase\""))
    }

    @Test
    fun builtInTemplatesResolveAndGenerateValidCompose() {
        assertTrue(BuiltInTemplates.all.any { it.id == "pocketbase" })
        assertTrue(BuiltInTemplates.all.any { it.id == "supabase-lite" })
        assertTrue(BuiltInTemplates.all.any { it.id == "node-app" })
        assertTrue(BuiltInTemplates.all.any { it.id == "cloudflared" })
        assertTrue(BuiltInTemplates.all.any { it.id == "tailscale" })

        val sb = BuiltInTemplates.all.first { it.id == "supabase-lite" }
        val resolved = BuiltInTemplates.resolveSecrets(sb, emptyMap())
        val env = sb.buildEnv(resolved)
        assertTrue(env.contains("POSTGRES_PASSWORD="))
        assertTrue(env.contains("JWT_SECRET="))
        assertTrue(env.contains("ANON_KEY="))
        assertTrue(env.contains("SERVICE_ROLE_KEY="))
    }

    @Test
    fun vmCommandBindsControlPortOnlyToLoopbackAndComputesBackoff() {
        val paths = VmPaths(
            vmDir = File("/tmp/vm"),
            baseImage = File("/tmp/vm/base.qcow2"),
            userDisk = File("/tmp/vm/user.qcow2"),
            kernel = File("/tmp/vm/vmlinuz"),
            initramfs = File("/tmp/vm/initramfs"),
            qmpSocket = File("/tmp/vm/qmp.sock"),
            qemuBinary = File("/lib/libqemu-system-aarch64.so"),
            nativeLibDir = File("/lib")
        )
        val cmd = VmManager.buildQemuCommand(paths, VmConfig(vcpus = 2, ramMb = 2048), "tok-abc")
        val joined = cmd.joinToString(" ")
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:7080-:7080"))
        assertFalse(joined.contains("hostfwd=tcp:0.0.0.0:7080"))
        assertTrue(joined.contains("pocketdock_token=tok-abc"))
        assertEquals(2, VmManager.backoffDelaySeconds(1))
        assertEquals(5, VmManager.backoffDelaySeconds(2))
        assertEquals(15, VmManager.backoffDelaySeconds(3))
        assertEquals(30, VmManager.backoffDelaySeconds(4))
    }
}
