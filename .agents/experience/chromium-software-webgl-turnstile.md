---
name: Linux 无 GPU 时 Chromium 默认软件 WebGL
description: Cloudflare Turnstile 报 600010 / No available adapters 且 canvas WebGL 为 null 时，给 Linux 上的 Chromium/Chrome/Edge 默认加 SwiftShader 参数
metadata:
  type: project
---

## Symptom

Linux（Xvfb/VNC，无 GPU）上 dsb 拉起的 Google Chrome 打开 Cloudflare 登录页时，Turnstile 一直失败，登录按钮保持 disabled。控制台报 `[Cloudflare Turnstile] Error: 600010.` 与 `No available adapters.`；页面内 `document.createElement("canvas").getContext("webgl")` 返回 `null`，而 `navigator.webdriver` 为 `false`、UA/plugins 正常。

## Cause

Turnstile 需要可用的 WebGL 适配器。无 GPU 的 Linux 环境里 Chrome 既没有硬件适配器，也没有自动退到软件渲染，所以 Turnstile 拿不到渲染器。UA、Cookie、`navigator.webdriver` 都不是原因。

## Fix

在 `PlaywrightService` 中新增 `browser.chromium.softwareWebgl` 配置与 `SOFTWARE_WEBGL_ARGS`（`--use-angle=swiftshader`、`--enable-unsafe-swiftshader`）。默认 Linux 开启、其他平台关闭；`chromiumArgs(BrowserChoice)` 同时服务 `buildOptions`（Playwright 持久化上下文）与 `cdpArgs`（自拉进程 + CDP）两条启动路径，覆盖 Chromium、Chrome 与 Edge，不影响 Firefox。用户若在 `browser.chrome.extraArgs` / `browser.edge.extraArgs` 里已写 `--use-angle`、`--use-gl`、`--enable-unsafe-swiftshader`，则不再追加默认值。

## Verification

- `mvn -pl playwright-server -Dtest=PlaywrightServiceTest,SkillDocConsistencyTest -Dgpg.skip test`：34 个测试通过。
- 端口 10053 + 独立 profile，不设 `browser.chrome.extraArgs`，新 jar 启动的 Chrome 命令行包含两个参数；`canvas.getContext("webgl")` 与 `"webgl2"` 均为 `true`，渲染器为 `ANGLE ... SwiftShader driver`。
