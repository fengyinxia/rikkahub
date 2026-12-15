<div align="center">
  <img src="docs/icon.png" alt="App 圖示" width="100" />
  <h1>RikkaHub</h1>

基於 Jetpack Compose 與 Material 3 Expressive 的原生 Android LLM 聊天客戶端，支援多種 AI 供應商。

[English](README.md) | 繁體中文 | [简体中文](README_ZH_CN.md)
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 專案簡介

RikkaHub 是一個原生 Android 聊天客戶端，可以在一個應用裡切換不同的 AI 供應商，支援 OpenAI / Google / Anthropic 相容 API 以及官方訂閱帳號登入，並整合了智慧體工具、工作區、Web 存取、媒體生成等功能。

本倉庫基於 [RikkaHub](https://github.com/rikkahub/rikkahub) 修改，新增了訂閱帳號供應商並精簡了發佈建置設定：

- 新增 **Command Code** 訂閱帳號支援
- 新增 **WorkBuddy AI（國際版）** 訂閱帳號支援
- 移除 Firebase / Play 渠道依賴，Release 套件僅建置 `arm64-v8a`
- 新增本機簽名設定與 GitHub Actions 自動打包工作流

## 功能特色

- 🎨 Material 3 Expressive 現代安卓設計
- 📱 Phone Use：讓 AI 操控手機
- 📦 工作區：基於 proot 的 Linux 智慧體環境
- 🎬 媒體生成（圖片、影片）
- 🔄 多種 AI 供應商：自定義 API / URL / 模型（相容 OpenAI、Google、Anthropic），以及訂閱帳號登入（ChatGPT、Grok、Command Code、WorkBuddy AI）
- 🖥️ Web 多端存取支援
- 🛠️ MCP 與 Skills 支援
- 📝 Markdown 渲染（程式碼高亮、數學公式、表格、Mermaid）
- 🔍 搜尋功能（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity 等）
- 🧩 Prompt 變量（模型名稱、時間等）
- 🤳 供應商二維碼匯出與匯入
- 🤖 智慧體自定義
- 🧠 基於檔案的記憶
- 📝 AI 翻譯
- 🌐 自定義 HTTP 請求頭與請求體
- 💌 SillyTavern 角色卡匯入

## 支援的供應商

| 類型 | 供應商 |
|---|---|
| 自定義 API | 相容 OpenAI、Google、Anthropic 的介面，可自定義 Base URL 與模型 |
| 訂閱帳號 | ChatGPT、Grok、Command Code、WorkBuddy AI（國際版） |

說明：

- 訂閱帳號供應商透過瀏覽器登入，憑據僅儲存在本機，屬於實驗性功能；服務方可能隨時調整或限制存取。
- **WorkBuddy AI** 目前僅支援國際版（`www.workbuddy.ai`）：模型列表從 `/v3/config` 讀取並在失敗時回退內建列表，帳號積分顯示在用量卡片中。
- **Command Code** 透過 Command Code Studio 瀏覽器流程登入，模型目錄與訂閱用量來自其 API。
- 本倉庫的最新建置套件見 [GitHub Releases](https://github.com/fengyinxia/rikkahub/releases)（arm64-v8a APK）。

## 建置

環境需求：

- Android Studio，或 JDK 17+ 與 Android SDK
- 建置 `web-ui` 需要 Node.js 22 與 pnpm 11

常用 Gradle 指令：

```bash
./gradlew assembleDebug     # 建置 Debug APK
./gradlew assembleRelease   # 建置 Release APK（arm64-v8a）
./gradlew test              # 執行 JVM 單元測試
./gradlew lint              # 執行 Android Lint
./gradlew spotlessApply     # 格式化改動過的 Kotlin 檔案
```

說明：

- 建置不再需要 `google-services.json`。
- `web-ui` 由 `web` 模組的 pre-build 任務自動建置；全新檢出的倉庫需先在 `web-ui/` 目錄執行 `pnpm install --frozen-lockfile`。
- Release 簽名從專案根目錄未追蹤的 `local.properties` 讀取 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`。

## 自動打包工作流

`.github/workflows/` 中包含兩個工作流：

- **Release**（`release.yml`）：推送版本號 tag（如 `3.4.0`）時觸發，且 tag 必須與 `app/build.gradle.kts` 中的 `versionName` 一致。建置 Release APK 並建立 **draft** GitHub Release，產物為 `rikkahub-<版本>-arm64-v8a.apk` 和 `mapping-<版本>.zip`。
- **Daily Build**（`daily-build.yml`）：每天 UTC 09:00、18:00（北京時間 17:00、次日 02:00）自動觸發，也支援 `workflow_dispatch` 手動觸發。過去 24 小時沒有新提交時略過；否則建置並更新 `nightly` Prerelease，包含 APK 與 `mapping.txt`。

兩個工作流都需要在倉庫 Secrets 中設定：

- `KEY_BASE64`：base64 編碼的簽名 keystore，解碼到 `app/app.key`
- `SIGNING_CONFIG`：完整的 `local.properties` 簽名設定內容

## 專案結構

- `app`：Android 應用 UI、ViewModel 與核心聊天邏輯
- `ai`：AI 供應商 SDK 抽象與具體實作
- `search`：搜尋供應商 SDK
- `speech`：TTS 與 ASR 實作
- `document`：文件解析（PDF、DOCX、PPTX、EPUB）
- `web`：內嵌 Web 服務模組與 `web-ui` React 前端
- `workspace`：基於 proot 的沙箱工作區與 SSH 環境
- `terminal`：終端模擬器核心
- `mediagen`：圖片與影片生成供應商接入
- `oauth`：OAuth 工具與本機回調服務
- `material3`、`ui`、`common`：共享 UI 元件與通用工具

## 技術棧

- [Kotlin](https://kotlinlang.org/)（開發語言）
- [Koin](https://insert-koin.io/)（依賴注入）
- [Jetpack Compose](https://developer.android.com/jetpack/compose)（UI 框架）
- [Material 3 Expressive](https://m3.material.io/)（UI 設計）
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3)（導航）
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore)（偏好資料儲存）
- [Room](https://developer.android.com/training/data-storage/room)（資料庫）
- [Coil](https://coil-kt.github.io/coil/)（圖片載入）
- [OkHttp](https://square.github.io/okhttp/)（HTTP 客戶端）
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization)（JSON 序列化）

## 致謝與授權

本專案基於 [RikkaHub](https://github.com/rikkahub/rikkahub)（作者 re-ovo 及貢獻者）。

本專案採用 [GNU Affero General Public License v3.0](LICENSE)（AGPL-3.0）授權開源。
