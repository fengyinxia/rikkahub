<div align="center">
  <img src="docs/icon.png" alt="App icon" width="100" />
  <h1>RikkaHub</h1>

A native Android LLM chat client with multi-provider support, built with Jetpack Compose and Material 3 Expressive.

[简体中文](README_ZH_CN.md) | [繁體中文](README_ZH_TW.md) | English
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## Overview

RikkaHub is a native Android chat client for switching between AI providers in one app. It supports OpenAI / Google / Anthropic compatible APIs as well as official subscription accounts, and bundles agent tools, workspaces, web access, media generation and more.

This repository is based on [RikkaHub](https://github.com/rikkahub/rikkahub) with additional subscription providers and a simplified release setup:

- Added **Command Code** subscription account support
- Added **WorkBuddy AI (international)** subscription account support
- Removed Firebase / Play flavor dependencies; release builds target `arm64-v8a`
- Added local signing config and CI release workflows

## Features

- 🎨 Material 3 Expressive design
- 📱 Phone Use: let the AI operate your phone
- 📦 Workspace: a proot-based Linux agent environment
- 🎬 Media generation (image and video)
- 🔄 Multiple AI providers: custom API / URL / models (OpenAI, Google, Anthropic compatible) and subscription accounts (ChatGPT, Grok, Command Code, WorkBuddy AI)
- 🖥️ Web access for multi-platform use
- 🛠️ MCP and Skills support
- 📝 Markdown rendering (code highlighting, LaTeX formulas, tables, Mermaid)
- 🔍 Search capabilities (Exa, Tavily, Zhipu, LinkUp, Brave, Perplexity, etc.)
- 🧩 Prompt variables (model name, time, etc.)
- 🤳 QR code export and import for providers
- 🤖 Agent customization
- 🧠 File-based memory
- 📝 AI translation
- 🌐 Custom HTTP request headers and request bodies
- 💌 SillyTavern character card import

## Providers

| Type | Providers |
|---|---|
| Custom API | OpenAI, Google, Anthropic compatible endpoints with custom base URL and models |
| Subscription account | ChatGPT, Grok, Command Code, WorkBuddy AI (international) |

Notes:

- Subscription account providers sign in through the browser and store credentials locally on the device. They are experimental: the upstream service may change or restrict access at any time.
- **WorkBuddy AI** currently supports the international build (`www.workbuddy.ai`) only. Models are loaded from `/v3/config` with a built-in fallback, and account credits are shown in the quota card.
- **Command Code** signs in through the Command Code Studio browser flow. Models and subscription usage are fetched from its API.
- Release downloads for this repository: [GitHub Releases](https://github.com/fengyinxia/rikkahub/releases) (arm64-v8a APK).

## Build

Requirements:

- Android Studio, or JDK 17+ with the Android SDK
- Node.js 22 and pnpm 11 for building `web-ui`

Common Gradle commands:

```bash
./gradlew assembleDebug     # Debug APK
./gradlew assembleRelease   # Release APK (arm64-v8a)
./gradlew test              # JVM unit tests
./gradlew lint              # Android Lint
./gradlew spotlessApply     # Format changed Kotlin files
```

Notes:

- `google-services.json` is not required.
- `web-ui` is built automatically by the `web` module's pre-build task. Run `pnpm install --frozen-lockfile` inside `web-ui/` first on a fresh clone.
- Release signing reads `storeFile`, `storePassword`, `keyAlias` and `keyPassword` from the untracked `local.properties` file in the project root.

## CI / Release Workflows

Two GitHub Actions workflows are included in `.github/workflows/`:

- **Release** (`release.yml`): triggered by pushing a version tag such as `3.4.0`. The tag must match `versionName` in `app/build.gradle.kts`. It builds the release APK and creates a **draft** GitHub Release with `rikkahub-<version>-arm64-v8a.apk` and `mapping-<version>.zip`.
- **Daily Build** (`daily-build.yml`): runs every day at 09:00 and 18:00 UTC (17:00 and 02:00 UTC+8), or manually via `workflow_dispatch`. It skips the build if there were no commits in the last 24 hours; otherwise it builds and updates the `nightly` prerelease with the APK and `mapping.txt`.

Both workflows require repository secrets:

- `KEY_BASE64`: base64-encoded signing keystore written to `app/app.key`
- `SIGNING_CONFIG`: complete `local.properties` content with signing settings

## Project Structure

- `app`: Android app UI, ViewModels and core chat logic
- `ai`: AI provider SDK abstraction and provider implementations
- `search`: search provider SDK
- `speech`: TTS and ASR implementations
- `document`: document parsing (PDF, DOCX, PPTX, EPUB)
- `web`: embedded web server module + `web-ui` React frontend
- `workspace`: proot-based sandboxed workspace and SSH environment
- `terminal`: terminal emulator core
- `mediagen`: image and video generation provider integrations
- `oauth`: OAuth helpers and loopback callback server
- `material3`, `ui`, `common`: shared UI components and utilities

## Tech Stack

- [Kotlin](https://kotlinlang.org/) (development language)
- [Koin](https://insert-koin.io/) (dependency injection)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI framework)
- [Material 3 Expressive](https://m3.material.io/) (UI design)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (navigation)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore) (preference storage)
- [Room](https://developer.android.com/training/data-storage/room) (database)
- [Coil](https://coil-kt.github.io/coil/) (image loading)
- [OkHttp](https://square.github.io/okhttp/) (HTTP client)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (JSON serialization)

## Credits & License

Based on [RikkaHub](https://github.com/rikkahub/rikkahub) by re-ovo and contributors.

This project is licensed under the [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0).
