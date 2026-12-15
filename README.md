<div align="center">
  <img src="docs/icon.png" alt="App 图标" width="100" />
  <h1>RikkaHub</h1>

基于 Jetpack Compose 与 Material 3 Expressive 的原生 Android LLM 聊天客户端，支持多种 AI 供应商。

[English](README_EN.md) | [繁體中文](README_ZH_TW.md) | 简体中文
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 项目简介

RikkaHub 是一个原生 Android 聊天客户端，可以在一个应用里切换不同的 AI 供应商，支持 OpenAI / Google / Anthropic 兼容 API 以及官方订阅账号登录，并集成了智能体工具、工作区、Web 访问、媒体生成等功能。

本仓库基于 [RikkaHub](https://github.com/rikkahub/rikkahub) 修改，新增了订阅账号供应商并精简了发布构建配置：

- 新增 **Command Code** 订阅账号支持
- 新增 **WorkBuddy AI（国际版）** 订阅账号支持
- 移除 Firebase / Play 渠道依赖，Release 包仅构建 `arm64-v8a`
- 新增本地签名配置和 GitHub Actions 自动打包工作流

## 功能特色

- 🎨 Material 3 Expressive 现代安卓设计
- 📱 Phone Use：让 AI 操控手机
- 📦 工作区：基于 proot 的 Linux 智能体环境
- 🎬 媒体生成（图片、视频）
- 🔄 多种 AI 供应商：自定义 API / URL / 模型（兼容 OpenAI、Google、Anthropic），以及订阅账号登录（ChatGPT、Grok、Command Code、WorkBuddy AI）
- 🖥️ Web 多端访问支持
- 🛠️ MCP 与 Skills 支持
- 📝 Markdown 渲染（代码高亮、数学公式、表格、Mermaid）
- 🔍 搜索功能（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity 等）
- 🧩 Prompt 变量（模型名称、时间等）
- 🤳 提供商二维码导出与导入
- 🤖 智能体自定义
- 🧠 基于文件的记忆
- 📝 AI 翻译
- 🌐 自定义 HTTP 请求头和请求体
- 💌 SillyTavern 角色卡导入

## 支持的供应商

| 类型 | 供应商 |
|---|---|
| 自定义 API | 兼容 OpenAI、Google、Anthropic 的接口，可自定义 Base URL 与模型 |
| 订阅账号 | ChatGPT、Grok、Command Code、WorkBuddy AI（国际版） |

说明：

- 订阅账号供应商通过浏览器登录，凭据仅保存在本机，属于实验性功能；服务方可能随时调整或限制访问。
- **WorkBuddy AI** 目前仅支持国际版（`www.workbuddy.ai`）：模型列表从 `/v3/config` 读取并在失败时回退内置列表，账号积分显示在用量卡片中。
- **Command Code** 通过 Command Code Studio 浏览器流程登录，模型目录和订阅用量来自其 API。
- 本仓库的最新构建包见 [GitHub Releases](https://github.com/fengyinxia/rikkahub/releases)（arm64-v8a APK）。

## 构建

环境要求：

- Android Studio，或 JDK 17+ 与 Android SDK
- 构建 `web-ui` 需要 Node.js 22 与 pnpm 11

常用 Gradle 命令：

```bash
./gradlew assembleDebug     # 构建 Debug APK
./gradlew assembleRelease   # 构建 Release APK（arm64-v8a）
./gradlew test              # 运行 JVM 单元测试
./gradlew lint              # 运行 Android Lint
./gradlew spotlessApply     # 格式化改动过的 Kotlin 文件
```

说明：

- 构建不再需要 `google-services.json`。
- `web-ui` 由 `web` 模块的 pre-build 任务自动构建；全新检出的仓库需先在 `web-ui/` 目录执行 `pnpm install --frozen-lockfile`。
- Release 签名从项目根目录未跟踪的 `local.properties` 读取 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`。

## 自动打包工作流

`.github/workflows/` 中包含两个工作流：

- **Release**（`release.yml`）：推送版本号 tag（如 `3.4.0`）时触发，且 tag 必须与 `app/build.gradle.kts` 中的 `versionName` 一致。构建 Release APK 并创建 **draft** GitHub Release，产物为 `rikkahub-<版本>-arm64-v8a.apk` 和 `mapping-<版本>.zip`。
- **Daily Build**（`daily-build.yml`）：每天 UTC 09:00、18:00（北京时间 17:00、次日 02:00）自动触发，也支持 `workflow_dispatch` 手动触发。过去 24 小时没有新提交时跳过；否则构建并更新 `nightly` Prerelease，包含 APK 与 `mapping.txt`。

两个工作流都需要在仓库 Secrets 中配置：

- `KEY_BASE64`：base64 编码的签名 keystore，解码到 `app/app.key`
- `SIGNING_CONFIG`：完整的 `local.properties` 签名配置内容

## 项目结构

- `app`：Android 应用 UI、ViewModel 与核心聊天逻辑
- `ai`：AI 供应商 SDK 抽象和具体实现
- `search`：搜索供应商 SDK
- `speech`：TTS 与 ASR 实现
- `document`：文档解析（PDF、DOCX、PPTX、EPUB）
- `web`：内嵌 Web 服务模块与 `web-ui` React 前端
- `workspace`：基于 proot 的沙箱工作区与 SSH 环境
- `terminal`：终端模拟器核心
- `mediagen`：图片与视频生成供应商接入
- `oauth`：OAuth 工具与本地回调服务
- `material3`、`ui`、`common`：共享 UI 组件与通用工具

## 技术栈

- [Kotlin](https://kotlinlang.org/)（开发语言）
- [Koin](https://insert-koin.io/)（依赖注入）
- [Jetpack Compose](https://developer.android.com/jetpack/compose)（UI 框架）
- [Material 3 Expressive](https://m3.material.io/)（UI 设计）
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3)（导航）
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore)（偏好数据存储）
- [Room](https://developer.android.com/training/data-storage/room)（数据库）
- [Coil](https://coil-kt.github.io/coil/)（图片加载）
- [OkHttp](https://square.github.io/okhttp/)（HTTP 客户端）
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization)（JSON 序列化）

## 致谢与许可证

本项目基于 [RikkaHub](https://github.com/rikkahub/rikkahub)（作者 re-ovo 及贡献者）。

本项目采用 [GNU Affero General Public License v3.0](LICENSE)（AGPL-3.0）许可证开源。
