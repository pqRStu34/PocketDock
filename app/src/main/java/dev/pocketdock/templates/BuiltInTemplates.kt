package dev.pocketdock.templates

import dev.pocketdock.data.model.AppTemplate
import dev.pocketdock.data.model.SecretFieldSpec

object BuiltInTemplates {

    val all: List<AppTemplate> = listOf(
        AppTemplate(
            id = "pocketbase",
            name = "PocketBase",
            category = "Backend",
            description = "Single-binary Go backend with SQLite, Auth, Realtime & Admin UI. Ideal for Android hosting.",
            ramEstimateMb = 48,
            diskEstimateMb = 60,
            defaultPorts = listOf(8090 to 8090),
            notes = "Admin UI available at http://127.0.0.1:8090/_/ after startup.",
            buildCompose = {
                """
                services:
                  pocketbase:
                    image: ghcr.io/muchobien/pocketbase:latest
                    container_name: pocketbase
                    restart: unless-stopped
                    ports:
                      - "8090:8090"
                    volumes:
                      - pb_data:/pb_data
                    networks:
                      - pocketdock_net

                volumes:
                  pb_data:

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            }
        ),
        AppTemplate(
            id = "node-app",
            name = "Node.js 22 Server",
            category = "Runtime",
            description = "Lightweight Node.js 22 Alpine HTTP starter ready for Express/Fastify APIs or mounted projects.",
            ramEstimateMb = 110,
            diskEstimateMb = 180,
            defaultPorts = listOf(3000 to 3000),
            notes = "Replace the inline command or mount your app folder into /app.",
            buildCompose = {
                """
                services:
                  node-app:
                    image: node:22-alpine
                    container_name: node-app
                    restart: unless-stopped
                    working_dir: /app
                    command: >
                      sh -c 'node -e "const http=require(\"http\");
                      http.createServer((req,res)=>{res.writeHead(200,{\"Content-Type\":\"application/json\"});
                      res.end(JSON.stringify({ok:true,runtime:\"PocketDock Node.js\",url:req.url,time:new Date()}));})
                      .listen(3000,\"0.0.0.0\",()=>console.log(\"Node listening on :3000\"));"'
                    ports:
                      - "3000:3000"
                    volumes:
                      - node_data:/app
                    networks:
                      - pocketdock_net

                volumes:
                  node_data:

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            }
        ),
        AppTemplate(
            id = "redis",
            name = "Redis 7",
            category = "Database",
            description = "Fast in-memory key-value store & cache with append-only persistence.",
            ramEstimateMb = 24,
            diskEstimateMb = 45,
            defaultPorts = listOf(6379 to 6379),
            secretFields = listOf(
                SecretFieldSpec(
                    key = "REDIS_PASSWORD",
                    label = "Redis Password",
                    hint = "Leave blank to auto-generate",
                    autoGenerate = true
                )
            ),
            buildCompose = {
                """
                services:
                  redis:
                    image: redis:7-alpine
                    container_name: redis
                    restart: unless-stopped
                    command: ["redis-server", "--appendonly", "yes", "--requirepass", "${'$'}{REDIS_PASSWORD}"]
                    ports:
                      - "6379:6379"
                    volumes:
                      - redis_data:/data
                    networks:
                      - pocketdock_net

                volumes:
                  redis_data:

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            }
        ),
        AppTemplate(
            id = "postgres",
            name = "PostgreSQL 16",
            category = "Database",
            description = "Mobile-tuned PostgreSQL 16 Alpine (shared_buffers=64MB, max_connections=30).",
            ramEstimateMb = 128,
            diskEstimateMb = 260,
            defaultPorts = listOf(5432 to 5432),
            secretFields = listOf(
                SecretFieldSpec(
                    key = "POSTGRES_PASSWORD",
                    label = "Postgres Password",
                    hint = "Auto-generated if left empty",
                    autoGenerate = true
                )
            ),
            buildCompose = {
                """
                services:
                  postgres:
                    image: postgres:16-alpine
                    container_name: postgres
                    restart: unless-stopped
                    command: ["postgres", "-c", "shared_buffers=64MB", "-c", "max_connections=30"]
                    environment:
                      POSTGRES_USER: postgres
                      POSTGRES_PASSWORD: ${'$'}{POSTGRES_PASSWORD}
                      POSTGRES_DB: appdb
                    ports:
                      - "5432:5432"
                    volumes:
                      - pg_data:/var/lib/postgresql/data
                    networks:
                      - pocketdock_net

                volumes:
                  pg_data:

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            }
        ),
        AppTemplate(
            id = "supabase-lite",
            name = "Supabase Lite",
            category = "Backend",
            description = "Curated self-hosted Supabase (Postgres + GoTrue Auth + PostgREST + Studio). Recommended on 6–8 GB+ RAM devices.",
            ramEstimateMb = 1450,
            diskEstimateMb = 2200,
            defaultPorts = listOf(3000 to 3010, 5432 to 5432, 8000 to 8000),
            secretFields = listOf(
                SecretFieldSpec(
                    key = "POSTGRES_PASSWORD",
                    label = "Database Password",
                    hint = "Auto-generated if empty",
                    autoGenerate = true
                ),
                SecretFieldSpec(
                    key = "JWT_SECRET",
                    label = "JWT Secret (32+ chars)",
                    hint = "Used to sign anon/service keys",
                    autoGenerate = true
                )
            ),
            notes = "Skips Logflare/Vector/Analytics/imgproxy to fit mobile RAM. For the full official stack, import Supabase's docker-compose.yml in Stacks.",
            buildCompose = {
                """
                services:
                  db:
                    image: supabase/postgres:15.6.1.143
                    container_name: supabase-db
                    restart: unless-stopped
                    command: ["postgres", "-c", "shared_buffers=128MB", "-c", "max_connections=40"]
                    environment:
                      POSTGRES_PASSWORD: ${'$'}{POSTGRES_PASSWORD}
                      POSTGRES_DB: postgres
                    ports:
                      - "5432:5432"
                    volumes:
                      - sb_db_data:/var/lib/postgresql/data
                    networks:
                      - pocketdock_net

                  auth:
                    image: supabase/gotrue:v2.164.0
                    container_name: supabase-auth
                    restart: unless-stopped
                    depends_on: [db]
                    environment:
                      GOTRUE_API_HOST: 0.0.0.0
                      GOTRUE_API_PORT: 9999
                      API_EXTERNAL_URL: http://127.0.0.1:8000
                      GOTRUE_DB_DRIVER: postgres
                      GOTRUE_DB_DATABASE_URL: postgres://supabase_auth_admin:${'$'}{POSTGRES_PASSWORD}@db:5432/postgres
                      GOTRUE_SITE_URL: http://127.0.0.1:3010
                      GOTRUE_JWT_SECRET: ${'$'}{JWT_SECRET}
                      GOTRUE_JWT_EXP: 3600
                      GOTRUE_DISABLE_SIGNUP: "false"
                    networks:
                      - pocketdock_net

                  rest:
                    image: postgrest/postgrest:v12.2.0
                    container_name: supabase-rest
                    restart: unless-stopped
                    depends_on: [db]
                    environment:
                      PGRST_DB_URI: postgres://authenticator:${'$'}{POSTGRES_PASSWORD}@db:5432/postgres
                      PGRST_DB_SCHEMAS: public,storage
                      PGRST_DB_ANON_ROLE: anon
                      PGRST_JWT_SECRET: ${'$'}{JWT_SECRET}
                    ports:
                      - "8000:3000"
                    networks:
                      - pocketdock_net

                  studio:
                    image: supabase/studio:20241028-5152063
                    container_name: supabase-studio
                    restart: unless-stopped
                    depends_on: [rest, auth]
                    environment:
                      STUDIO_PG_META_URL: http://rest:3000
                      POSTGRES_PASSWORD: ${'$'}{POSTGRES_PASSWORD}
                      SUPABASE_URL: http://127.0.0.1:8000
                      SUPABASE_PUBLIC_URL: http://127.0.0.1:8000
                      SUPABASE_ANON_KEY: ${'$'}{ANON_KEY}
                      SUPABASE_SERVICE_KEY: ${'$'}{SERVICE_ROLE_KEY}
                    ports:
                      - "3010:3000"
                    networks:
                      - pocketdock_net

                volumes:
                  sb_db_data:

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            },
            buildEnv = { raw ->
                val pgPass = raw["POSTGRES_PASSWORD"]?.takeIf { it.isNotBlank() } ?: SupabaseJwtGenerator.randomHex(16)
                val jwtSecret = raw["JWT_SECRET"]?.takeIf { it.length >= 32 } ?: SupabaseJwtGenerator.randomHex(24)
                val anonKey = SupabaseJwtGenerator.generateRoleJwt(jwtSecret, "anon")
                val serviceKey = SupabaseJwtGenerator.generateRoleJwt(jwtSecret, "service_role")
                """
                POSTGRES_PASSWORD=$pgPass
                JWT_SECRET=$jwtSecret
                ANON_KEY=$anonKey
                SERVICE_ROLE_KEY=$serviceKey
                """.trimIndent()
            }
        ),
        AppTemplate(
            id = "caddy",
            name = "Caddy Reverse Proxy",
            category = "Ingress",
            description = "Route paths/hostnames to any container on pocketdock_net via a single host port (:8080).",
            ramEstimateMb = 32,
            diskEstimateMb = 50,
            defaultPorts = listOf(8080 to 8080),
            isIngress = true,
            notes = "Exposes port 8080 so Android doesn't need privileged port 80.",
            buildCompose = {
                """
                services:
                  caddy:
                    image: caddy:2-alpine
                    container_name: caddy
                    restart: unless-stopped
                    ports:
                      - "8080:8080"
                    command: ["caddy", "reverse-proxy", "--from", ":8080", "--to", "pocketbase:8090"]
                    volumes:
                      - caddy_data:/data
                      - caddy_config:/config
                    networks:
                      - pocketdock_net

                volumes:
                  caddy_data:
                  caddy_config:

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            }
        ),
        AppTemplate(
            id = "cloudflared",
            name = "Cloudflare Tunnel",
            category = "Ingress",
            description = "Publish your Android-hosted services over HTTPS anywhere—no router port forwarding required.",
            ramEstimateMb = 38,
            diskEstimateMb = 65,
            defaultPorts = emptyList(),
            isIngress = true,
            secretFields = listOf(
                SecretFieldSpec(
                    key = "CF_TUNNEL_TOKEN",
                    label = "Tunnel Token",
                    hint = "Paste token from Cloudflare Zero Trust dashboard",
                    autoGenerate = false,
                    secret = true
                )
            ),
            notes = "Point tunnel ingress hostnames to internal service URLs like http://pocketbase:8090 or http://node-app:3000.",
            buildCompose = {
                """
                services:
                  cloudflared:
                    image: cloudflare/cloudflared:latest
                    container_name: cloudflared
                    restart: unless-stopped
                    command: ["tunnel", "--no-autoupdate", "run", "--token", "${'$'}{CF_TUNNEL_TOKEN}"]
                    networks:
                      - pocketdock_net

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            }
        ),
        AppTemplate(
            id = "tailscale",
            name = "Tailscale (Userspace)",
            category = "Ingress",
            description = "Private WireGuard mesh access to hosted services from any device in your tailnet.",
            ramEstimateMb = 45,
            diskEstimateMb = 90,
            defaultPorts = emptyList(),
            isIngress = true,
            secretFields = listOf(
                SecretFieldSpec(
                    key = "TS_AUTHKEY",
                    label = "Tailscale Auth Key",
                    hint = "tskey-auth-... from Tailscale Admin Console",
                    autoGenerate = false,
                    secret = true
                )
            ),
            notes = "Runs in userspace networking mode (TS_USERSPACE=true) so it works cleanly inside QEMU SLIRP without /dev/net/tun.",
            buildCompose = {
                """
                services:
                  tailscale:
                    image: tailscale/tailscale:latest
                    container_name: tailscale
                    hostname: pocketdock-phone
                    restart: unless-stopped
                    environment:
                      TS_AUTHKEY: ${'$'}{TS_AUTHKEY}
                      TS_USERSPACE: "true"
                      TS_STATE_DIR: /var/lib/tailscale
                    volumes:
                      - ts_state:/var/lib/tailscale
                    networks:
                      - pocketdock_net

                volumes:
                  ts_state:

                networks:
                  pocketdock_net:
                    external: true
                """.trimIndent()
            }
        )
    )

    fun resolveSecrets(template: AppTemplate, userProvided: Map<String, String>): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (field in template.secretFields) {
            val valStr = userProvided[field.key]?.trim().orEmpty()
            out[field.key] = when {
                valStr.isNotBlank() -> valStr
                field.autoGenerate -> SupabaseJwtGenerator.randomHex(20)
                else -> ""
            }
        }
        return out
    }
}
