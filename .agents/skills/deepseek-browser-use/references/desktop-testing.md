# 外部 WebView2 接入与验收

用于已开启 CDP 调试端口的 Windows WebView2（包括 Tauri），也可接入任何带 `--remote-debugging-port` 的 Chrome/Edge；Linux 的 Tauri 使用 WebKitGTK，不提供 CDP，无法 attach：保持应用开发模式运行，用 dsb 启动的 Chrome 打开其前端开发地址测试，依赖 `invoke()` 的功能标为未验证；macOS 未验证。Windows 上启动前设置 `WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS=--remote-debugging-port=9222` 打开调试端口。测试独立构建，不替换用户已安装 App。

## 连接与生命周期

```powershell
dsb -e 'return await browserUse.targets({endpoint:"http://127.0.0.1:9222"})'
dsb -e 'await browserUse.attach({endpoint:"http://127.0.0.1:9222",url:"http://tauri.localhost/"})' --state
dsb close
```

endpoint 是调试地址，不是 dsb 服务端口。`targets` 每项含 `targetId`、`url`、`type`、`title`，多窗口按 title 辨认后用 `--target-id` 精确选择。零个匹配返回 `EXTERNAL_TARGET_NOT_FOUND`，多个返回 `EXTERNAL_TARGET_AMBIGUOUS`，均附 `targets` 候选和 `matched` 数；任务已存在返回 `TASK_ALREADY_EXISTS`。这些都是 `actionStatus:not-started`、`retrySafe:true`，修正选择后可直接重试。复用任务绑定，不覆盖已有任务。回执记录 mode、targetId、URL、目标类型、product、生命周期所有权；宿主及后端状态无法确认时标 unknown。改用 `--summary` 时两者只回一行，候选按 `title|url|targetId` 列出。

外部任务固定目标，不认领弹窗、不自动补页签、不允许切换或关闭页签。目标关闭或断线后需明确重新 attach。`close`（含 `--close-browser`）只断开本任务连接，保留宿主和其他任务。

切换到另一个已转发的设备时，先用 `targets` 确认目标。默认 `replace:false` 不覆盖任务，显式 `replace:true` 仅允许替换本任务的外部 CDP 连接，不替换 dsb 启动的浏览器。新连接失败或目标不唯一时保留旧绑定，成功后 `data.replaced` 表示是否替换了原连接。确认回执中的目标后，另起脚本操作页面，旧脚本的句柄不会移交：

```powershell
dsb -e 'return await browserUse.attach({endpoint:browserUse.args.endpoint,replace:true})' --arg endpoint=http://127.0.0.1:9223
dsb -e 'return {title:await page.title(), url:await page.url()}'
```

也可以先 `await browserUse.close({})` 再 `await browserUse.attach({endpoint})`，但新连接失败时不会恢复旧连接。脚本中的 `replace` 不创建或移除 ADB 转发，手动创建的转发由创建者清理。

## 环境校验

URL/Tauri 标志不能证明真实后端。项目提供只读断言，核验 URL、版本、mock 状态及后端身份；缺失字段和 unknown 不能当作 real。

```powershell
dsb -e 'return await browserUse.clickElementBySelector({selector:"#refresh",mode:"mouse",precondition:browserUse.args.environment,expect:browserUse.args.business})' --arg "environment=$(Get-Content -Raw environment.json)" --arg "business=$(Get-Content -Raw business.json)" --out refresh.txt
```

`precondition` 复用 [expect 比较器](command-reliability.md)，在动作前检查；失败返回 `PRECONDITION_FAILED`、`actionExecuted:false`。每次按需传入，不是持久保证；环境仍可能在检查后变化。结果保留 `preconditionResult`、`expectResult`。表达式须只读。

## 交互与离线报告

窗口调整完成后，核对显式截图的 `data.capture.observation.viewport` 与目标 CSS 尺寸、`devicePixelRatio`、`visibilityState`、观测时间及 `capture.image` 像素尺寸。读取不可用时记录未验证；CDP 的可见状态不能确认原生窗口最大化或最小化。窗口最小化时页面可能仍报告旧视口，必要时由宿主恢复窗口后重新观测，不能用旧截图通过尺寸验收。

`mode:mouse` / `mode:native` 不自动降级为 JS。auto 可降级；读取 `requestedMode`、`actualMode`（兼容 mode）、fallbackReason 和命中信息。JS 业务成功不能报告为鼠标路径成功。未知动作先回读，不重放补证据。

```powershell
dsb report --record-dir logs/agent/native-test --out report.txt --markdown report.md
```

报告只读已有记录，不操作浏览器。JSON 保留响应证据、命令/动作/业务状态及成功、失败、跳过、未知计数；Markdown 是证据索引。缺响应和未知动作不补成成功；新脱敏记录保留协议状态，detailsRedacted 不再强制将命令标为未知，旧记录无法恢复的细节仍为未知；执行前被拒绝（`ok:false`、`actionStatus:not-started`）计为失败，`actionStatus:unknown` 仍计未知，每步附 `actionStatus` 和 `errorCode`。未记录用例无法推断；截图路径不证明图片存在或完整，按 [测试与证据](testing-evidence.md) 核验。版本、时间及真实/模拟身份缺失时仍是未知。

连接信息中 `attachment` 是固定快照（targetId、attachedUrl、attachedAt），`page` 是本次观测（currentUrl、title、observedAt、available）。旧 url 字段仅为兼容保留，表示连接时地址；页面恢复不更新 attachment。environment 仍为 unknown，只有独立业务证据才能证明应用使用真实后端。报告按 children 展开 batch，明确执行和未执行；不能从缺失记录补造成功。

## Android WebView 接入（`--adb` + `--package`）

用于已开启 `WebView.setWebContentsDebuggingEnabled(true)` 的 Android debug 构建（Tauri Android 或原生 WebView 应用；仅在 `BuildConfig.DEBUG` 下开启，release 包不得开启）。`dsb` 会自动查找目标进程 PID 与 `@webview_devtools_remote_<pid>`，分配空闲本地端口建立 `adb forward`，探测 `/json/version`（或 `/json/list`）后再附着，无需手动转发端口：

```powershell
dsb start --adb <serial> --package <pkg> --list-targets
dsb start --adb <serial> --package <pkg> --target-id <confirmed-id> --replace
dsb -e 'return await page.evaluate(() => ({title:document.title, origin:location.origin}))'
```

- `--adb` 与 `--package` 必须成对传给 `start`；`start` 上的 `--url` / `--target-id` **仅用于 Android WebView 附着时挑选目标页**（普通桌面浏览器任务直接 `dsb start` 后用 `dsb -e 'await page.goto(...)'` 导航）。已有转发时，用 `browserUse.targets({endpoint})` 枚举，再用 `browserUse.attach({endpoint,targetId})` 连接。
- 复用本任务和端口。先按标题、URL 和目标 ID 核对列表，不要默认选第一项。首次连接省略 `--replace`；仅切换本任务的外部绑定时加它，不先 close。新目标明确失败时旧绑定保留；响应不确定时先另起脚本核对页面，不重放。切换后先核对再操作。不要把带凭据的 URL 放入命令行。
- `document`、`location`、`navigator` 和存储等页面全局变量写在 `page.evaluate` 内；脚本参数用 `--arg url=...` 传给 `browserUse.args.url`，不用 `--url`。
- `start --adb` 按任务 ID 记录转发端口；`close` 断开连接并移除本任务的转发，不关闭手机端 App。
- 后端初始化 Playwright driver 时会自动兼容 Android WebView 不支持 `Browser.setDownloadBehavior`（`Browser context management is not supported`）的情况，默认 10049 端口可直接同时服务桌面浏览器与 Android WebView，无需额外开启兼容端口或外部 driver。
- 发现或转发失败时返回 `actionStatus:not-started`、`retrySafe:true`，错误码包括 `ADB_UNAVAILABLE`、`ANDROID_WEBVIEW_NOT_FOUND`、`ANDROID_WEBVIEW_DEBUG_OFF`、`ADB_FORWARD_FAILED`、`CDP_DISCOVERY_FAILED`。
