---
title: PocketDock Auto-Release Runner
emoji: 📦
colorFrom: gray
colorTo: blue
sdk: docker
app_port: 7860
pinned: false
---

# Private GitHub Auto-Release Runner (Hugging Face Docker Space)

Runs your own private CI & auto-release pipeline for **any public or private GitHub repository** connected to your account—no GitHub Actions required.

## Setup (3 Minutes)

1. **Create a Fine-Grained GitHub Token**
   GitHub → **Settings → Developer settings → Personal access tokens → Fine-grained tokens**
   - Resource owner: your account
   - Repository access: **All repositories** (or select specific private/public repos)
   - Permissions:
     - **Contents**: Read and write *(needed to clone private repos & publish Releases/APKs)*
     - **Metadata**: Read-only

2. **Create a Private Hugging Face Space**
   - SDK: **Docker** (blank)
   - Visibility: **Private**
   - Copy the contents of `hf-release-space/` (`README.md`, `Dockerfile`, `runner.py`) into the Space repo and push.

3. **Add Space Secrets (Settings → Variables and secrets)**
   | Secret / Variable | Required | Default | Description |
   | --- | --- | --- | --- |
   | `GITHUB_TOKEN` | **Yes (Secret)** | — | Fine-grained GitHub PAT with Contents R/W |
   | `WATCH_REPOS` | No | *(auto-discover)* | Comma-separated `owner/repo` list. If empty, auto-discovers repos owned by the token user that have `app/build.gradle.kts` or `.release-runner.json`. |
   | `BRANCH` | No | `main` | Default branch override (empty uses repo's `default_branch`) |
   | `POLL_INTERVAL_SEC` | No | `120` | Seconds between ETag-cached checks (304s don't consume rate limit) |
   | `AUTO_DISCOVER` | No | `true` | Auto-discover new private/public repos created on the account |
   | `WEBHOOK_SECRET` | No (Secret) | — | Optional HMAC-SHA256 secret for `POST /webhook/github` |
   | `KEEP_RELEASES` | No | `5` | Max auto-generated `build-*` releases to keep per repo (`0` = keep all) |
   | `SKIP_TESTS` | No | `false` | Set `true` to run only `assembleDebug` instead of `testDebugUnitTest assembleDebug` |

## Optional Per-Repo Config (`.release-runner.json`)

Place this optional file in the root of any new private/public repo to customize its build:

```json
{
  "branch": "main",
  "prebuild_commands": [
    "cd guest-agent && go test -race ./... && cd .. && ./scripts/build_agent.sh"
  ],
  "gradle_tasks": ["testDebugUnitTest", "assembleDebug"],
  "artifacts": [
    "app/build/outputs/apk/debug/app-debug.apk",
    "guest-agent/dist/pocketdock-agent-arm64"
  ],
  "tag_prefix": "build-"
}
```

## Notes
- **Private Space ↔ Private Repo:** Uses authenticated outbound polling with `If-None-Match` ETags, so neither the Hugging Face Space nor the GitHub repo ever needs to be public.
- **Idle sleep:** Free Hugging Face Spaces sleep after inactivity; open the Space URL (or hit `/health`) to wake it, and it will immediately check all repos for new commits.
- **Security:** Tokens are passed via ephemeral git `http.extraheader` environment variables and never saved to `.git/config` or build logs.
