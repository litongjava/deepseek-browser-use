# Linux 无 GPU 环境的 WebGL 与 Cloudflare Turnstile

记录一次真实故障：dsb 在 Linux（Xvfb/VNC，无 GPU）上拉起的 Google Chrome 没有可用的 WebGL，导致 Cloudflare Turnstile 校验一直失败。现在服务端在 Linux 上默认启用软件 WebGL（SwiftShader），并留了配置开关。

## 症状

- 环境：Linux，Google Chrome 155.0.8059.84，dsb 后端以有头模式运行，窗口显示在 Xvfb/VNC `:1`。
- Cloudflare 登录页的 Turnstile 一直失败，登录按钮保持 disabled。
- 页面控制台报：

  ```
  [Cloudflare Turnstile] Error: 600010.
  No available adapters.
  ```

- 页面内检测：

  ```js
  document.createElement("canvas").getContext("webgl") === null
  ```

- `navigator.webdriver` 为 `false`，UA、plugins 看起来都正常 —— 这些指标正常不能排除 WebGL 缺失。

## 根因

Turnstile 需要一个可用的图形适配器。Xvfb / 容器 / 没有 GPU 直通的 Linux 机器上，Chrome 可能既拿不到硬件 WebGL，也没有自动退到软件渲染，于是 `canvas.getContext("webgl")` 返回 `null`。Turnstile 报 `600010` / `No available adapters`，校验组件不会进入可用状态，登录按钮也就不会启用。

问题不在 UA、Cookie、`navigator.webdriver` 或代理，而在浏览器这一层的 WebGL 能力。

## 默认行为

从本次改动起，Chromium 系浏览器在 Linux 上默认追加两个启动参数：

```
--use-angle=swiftshader
--enable-unsafe-swiftshader
```

覆盖范围：

| 浏览器 | 是否默认启用 |
| --- | --- |
| 内置 Chromium | 是（Linux） |
| 本机 Google Chrome | 是（Linux） |
| 本机 Microsoft Edge | 是（Linux） |
| Firefox | 否 |

两条启动路径共用同一份参数，换浏览器或换 profile 不会漏配：

- Playwright 的 `launchPersistentContext`（托管 profile）；
- 服务自己拉进程 + `--remote-debugging-port` 的 CDP 路径（本机 Chrome 用户 profile、Edge）。

其他平台默认不启用，避免在没有问题时多付一份 CPU 渲染的开销。

## 配置

配置项：`browser.chromium.softwareWebgl`

| 取值 | 行为 |
| --- | --- |
| 不配 | Linux 开启，其他平台关闭 |
| `true` | 始终开启（包括 Windows / macOS） |
| `false` | 始终关闭（包括 Linux） |

可以写在 `app.properties`、`.env`、命令行 `-Dbrowser.chromium.softwareWebgl=false`，或通过环境变量覆盖。

### 用户显式配置优先

如果 `browser.chrome.extraArgs` 或 `browser.edge.extraArgs` 里已经出现以下任意一个参数，服务不再追加默认值：

- `--use-angle`（含 `--use-angle=...`）
- `--use-gl`（含 `--use-gl=...`）
- `--enable-unsafe-swiftshader`
- `--disable-unsafe-swiftshader`

这样既不会重复添加，也不会和用户选定的 ANGLE / GL 后端冲突。要让 dsb 恢复默认行为，删掉这些额外参数即可。

### 临时回退到手工配置

升级前的临时办法仍然有效：

```properties
browser.chrome.extraArgs=--use-angle=swiftshader,--enable-unsafe-swiftshader
```

但现在它只用于覆盖默认值；不配也能得到同样的参数。

## 验证

1. 重启后端，让新 jar 生效：

   ```bash
   dsb server restart --when-idle
   ```

2. 在页面里检查 WebGL：

   ```bash
   dsb -e 'return await page.evaluate(() => document.createElement("canvas").getContext("webgl") !== null)'
   ```

   期望结果为 `true`。

3. 查看 Chrome 进程命令行，确认两个参数都在：

   ```bash
   ps -eo args | grep -- '--use-angle=swiftshader'
   ```

4. 打开 Cloudflare 登录页，确认控制台不再出现 `600010` / `No available adapters`，登录按钮可用。

## 实测记录

2026-12-09，Linux（Google Chrome 155.0.8059.84），使用独立端口 `10053` 与独立托管 profile，启动命令没有设置 `browser.chrome.extraArgs`。

| 检查 | 结果 |
| --- | --- |
| `mvn -pl playwright-server -Dtest=PlaywrightServiceTest -Dgpg.skip test` | PASS：25 个测试，0 失败 |
| `mvn clean install -DskipTests -Dgpg.skip` | PASS：BUILD SUCCESS |
| `mvn -Pproduction ... package -Ddriver.platform=linux` | PASS：生成 61.6 MB 可执行 jar |
| `dsb server build` | PASS：归档到 `.dsb-backend/releases/<commit>/backend.jar`，不带 `--jar` 启动时默认选中新 jar |
| `cd dsb && go install .` | PASS：二进制已更新，版本 `dsb 1.0.0 (780aa44e-dirty)` |
| Chrome 进程命令行 | PASS：包含 `--use-angle=swiftshader` 与 `--enable-unsafe-swiftshader` |
| `canvas.getContext("webgl")` | PASS：`true` |
| `canvas.getContext("webgl2")` | PASS：`true` |
| 实际渲染器 | `ANGLE (Google, Vulkan 1.3.0 (SwiftShader Device (Subzero)...), SwiftShader driver)` |

说明：本次自动化验证使用无头 Chrome，参数路径与有头模式相同（都走 `cdpArgs`）。命令行检查与 WebGL 检测分别对 target jar 和 `dsb server build` 归档后的 release jar 各跑一次，两次都通过。验证完成后已执行 `dsb server stop --port 10053 --force`，后端与浏览器进程均已结束。未在独立的 `10053` 实例上重新过 Cloudflare 登录页；该页面的可复现症状与 workaround 来自故障现场记录，其登录态保留在原有服务上。
