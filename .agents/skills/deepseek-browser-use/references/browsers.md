# 浏览器、引擎与 profile

> 本文是 [SKILL.md](../SKILL.md) 的分册，按需阅读。

**一个浏览器，多个任务。** 服务用的是**本机安装的 Google Chrome**（没装才退回内嵌 Chromium）和**一份共享的持久化 profile**（默认在 `~/.config/browseruse/profiles/shared`）：所有任务共用同一个 Chrome 进程与同一份 profile，任务之间靠**页签**隔离。登录一次就留在 profile 里，后续任务不用再登。

> 为什么不再一个任务一份 profile：用户数据目录天生是单例 —— 同一个目录同时只允许一个 Chrome 进程（第二个进程会把命令行交给已有实例然后自己退出），所以「共用一份 profile」和「一个任务一个浏览器」只能二选一。现在的取舍是：**共用浏览器与 profile，页签按任务隔离**。
>
> Chrome 136 起不允许在默认用户数据目录上开启远程调试。不要通过降级浏览器或修改策略尝试绕过。只有用户明确要复制已有资料时，才用 `browserUse.cloneProfile` 离线复制已有 profile。复制不保证登录态可用。要新建一份空白 profile，见下文。

默认 `dsb start` 显示窗口；`--headful` 保留兼容，`--headless` 显式无头，两个开关不能同用。协议 `headless` 默认 `false`，批量命令相同。

**不指定 profile 时沿用已打开的浏览器。** 服务里已有用命名 profile 打开的 Chrome，而新任务没有指定 profile 和其他浏览器时，直接在这个 Chrome 里开页签，并用它的登录状态；返回的 `data.browser` 写明实际 profile。临时 profile 不共用。需要不带登录状态的浏览器时，用 `--ephemeral` 并换 `--port`。

**有头和无头可以同时运行。** 显示方式在浏览器启动时固定，所以同一个 Chrome 不能中途切换。服务里已有浏览器、而新任务要的显示方式不同（例如已有无头浏览器，新任务要 `--display :1`）时，服务会在同一端口另起一个 Chrome 给它，按显示方式区分：之后同样显示方式的任务都加入这个 Chrome。条件是两边都用本机 Chrome，且没有指定 `--ephemeral` 或 `--fake-media`；不满足时仍返回 `BROWSER_CONFIG_CONFLICT`，按 `hint` 处理。

**不同 profile 也可以同时运行。** 任务指定了另一份 profile 时，服务在同一端口为它另起一个 Chrome，已有浏览器和其他任务不受影响。当前任务要换 profile，先结束自己再启动：

```javascript
await browserUse.close({});
await browserUse.start({profile: "work"});
```

不需要关闭原来的浏览器，也不需要停服务或换端口。同一份 profile 只能由一个 Chrome 打开，所以它已经打开时，`headless` 和 `display` 要与现有窗口一致，否则返回 `BROWSER_CONFIG_CONFLICT`。

测语音/视频通话用 `--fake-media`（假麦克风/摄像头，仅 Chromium 系）；它与显示模式一样在浏览器启动时固定。

## 新建空白的持久化命名 profile

`dsb start --profile <名称>` 只选择已有 profile，`--ephemeral` 则在最后一个任务关闭时删除资料。要新建并保留一份空白 profile，当前版本可用 `cloneProfile` 复制一个**只含空 `Default` 子目录**的临时目录。不要复制用户的 Chrome 目录，也不要手动改托管目录、锁文件或密码存储标记。

以下 Bash 示例在 **dsb 服务端所在机器**执行，假定 CLI 连接本机服务。把 `work` 换成目标名称（首字符为英文字母或数字，其余可再用 `-`、`_`，总长 1–64）。远程服务必须能访问源目录，不能传客户端本地路径。

```bash
(
  set -eu
  name=work
  mkdir -p ./temp
  src=$(mktemp -d "$(pwd -P)/temp/dsb-empty-XXXXXXXX")
  mkdir "$src/Default"
  trap 'rmdir "$src/Default" "$src"' EXIT
  dsb -e '
    const {name, sourceUserDataDir} = browserUse.args;
    const result = await browserUse.cloneProfile({name, sourceUserDataDir, sourceProfileDirectory: "Default"});
    if (!result.ok) throw new Error(result.msg || "cloneProfile failed");
    const {profiles} = (await browserUse.listProfiles()).data;
    const p = profiles.find(p => p.source === "managed" && p.name === name);
    if (!p?.selectable || p.profileDirectory !== "Default") throw new Error(p?.reason || "Profile not selectable");
    return p;
  ' --arg "name=$name" --arg "sourceUserDataDir=$src" --raw
)
```

服务端拒绝同名目标，不要删除或覆盖旧资料。超时或验证失败先用 `listProfiles()` 回查，不要直接重试。只要求创建时，确认返回的名称和 `selectable: true` 即可，不要切换当前任务或启动浏览器。之后可用 `dsb start --profile work` 选择它。

## 通过命令行列举、复制和选择 profile

```powershell
dsb -e 'return await browserUse.listProfiles()'
dsb --timeout 900 -e 'return await browserUse.cloneProfile(browserUse.args)' --arg name=litongjava --arg 'sourceUserDataDir=<Chrome User Data>' --arg sourceProfileDirectory=Default
dsb --id 1001 start --browser chrome --headful --profile litongjava
# 或指定服务端独立目录；不能与 --profile 混用
dsb --id 1002 start --headful --user-data-dir "<独立 User Data>" --profile-directory Default
```

## 显示到 VNC、临时 profile 与清理登录状态

```shell
# 显示到 VNC 的 :1；默认端口已有无头浏览器时，会在同一端口另起一个显示在 :1 上的 Chrome
dsb --id 2001 start --display :1
# 敏感登录：临时 profile，最后一个任务 close 时连同登录状态一起删除。
# 它不能和别的浏览器并存，默认端口有其他任务时用独立端口
dsb --port 10050 start --display :1 --ephemeral
# 删除命名 profile
dsb -e 'await browserUse.deleteProfile({name:"litongjava"})'
# 删除某个端口的持久 profile：先停服务，再确认
dsb --port 10050 server stop
dsb --port 10050 server wipe-profile --yes
```

- `display` 和 `headless` 一样在启动时固定。`browserUse.listTasks()` 的 `data.browser` 是主浏览器，`data.sideBrowsers` 列出按显示方式或 profile 另起的浏览器，每个任务的 `headless`、`display` 也在任务行里。
- 按显示方式另起的浏览器用主 profile 旁边的单独目录，例如 `profile-display-1`，登录状态不和主 profile 共享，需要登录的站点在里面登录一次后会保留。`server wipe-profile` 会一并删除这些目录。
- 这个浏览器上的最后一个任务关闭后，浏览器和页面照样保留；`close --close-browser` 只关闭这个任务所在的浏览器，不影响另一个浏览器上的任务。
- 强杀服务（`server stop --keep-browser` 或 `kill -9`）来不及删除临时 profile，它会留在系统临时目录的 `dsb-ephemeral-*` 下，需要手动清理。
- `--ephemeral` 只支持 Chrome，不能与 `--profile`、`--user-data-dir` 同用。
- **Linux 桌面上页面一直没响应时，先截一张桌面图。** 弹出的可能是系统密钥环（keyring）解锁框：Chrome 启动时要向密钥环取加密密钥，没人解锁，所有页面都会卡住，日志里看不到原因。新建的托管 profile 已改用 `--password-store=basic`，不会再弹；此前建的 profile 仍用密钥环，因为换存储方式会丢掉登录状态。遇到解锁框时请用户解锁，或在不需要旧登录状态时用 `server wipe-profile` 重建。
- 最后一个任务关闭后检查 `ephemeralProfileDeleted`。Windows 文件句柄释放采用最多约两秒的重试等待；仍无法删除时返回 false、`warning` 和 `ephemeralProfilePath`，不能把关闭任务成功当成清理成功。

## profile 列表与选择规则

- `list_profiles` 返回 `data.profiles` 对象数组；`displayName` 优先取 Chrome Local State。只有命名托管项的 `name` 可供 `--profile` 使用，配置默认目录的 `name` 可能省略。本机 Chrome 子目录需显式选择或先复制。
- 命名副本位于 `browser.profiles.dir` 下，默认 `~/.config/browseruse/profiles/named/<名称>`；子目录归一为 `Default`。路径均属于服务端机器。
- 复制前关闭使用源目录的 Chrome。拒绝已存在目标、活跃源、符号链接及路径重叠；排除缓存和临时 LOCK 文件。`copiedFiles` / `copiedBytes` 在当前 JSON 配置下为十进制字符串。
- 克隆使用 `browser.command.hardTimeoutMs` 硬期限；`--timeout` 只改变客户端等待。超时后先检查目标和回执，不要自动重发。
- 显式选择目前只支持 Chrome。旧服务不声明 `list_profiles` 时 CLI 拒绝发送显式 start，未知名称不创建、不回退。
- 相同 profile 复用同一个浏览器，不同 profile 各用一个。只关闭自己的任务，不用 shutdown 清除其他人的任务。
- 用启动回执中的 `profile` / `userDataDir` / `profileDirectory` 与 `chrome://version` 的 Profile Path 交叉核验实际身份。`userProfile=false` 或 `profileSeenBefore=true` 均不能证明网站是否登录。复制后的凭据可能不可用，登录验证交给用户。

## 用哪个浏览器：`start` 时选（`browser` 参数）

**一个站点在这个浏览器下用不了，就换一个再试** —— 这是最容易见效的一招，不用改服务端配置。`start` 时传 `browser` 即可：

```json
{"method":"start","params":{"headless":true,"browser":"edge"}}
```

| `browser` 取值 | 用的是什么 | 说明 |
| --- | --- | --- |
| 不传（或 `auto`） | 本机安装的 Google Chrome，没装则内置 Chromium | 默认，行为与以前完全一致 |
| `chrome` | 本机安装的 Google Chrome | 没装会**直接失败**（不会偷偷换成内置的），失败信息里会说怎么改 |
| `edge` | 本机安装的 Microsoft Edge | 同上；Edge 用**它自己一份 profile**，登录态与 Chrome 那份不通用 |
| `chromium` | 内置的那份 Chromium（发行包内嵌；开发态是 Playwright 自带的） | 完全不碰本机 Chrome，适合「怀疑是本机 Chrome 的扩展／登录态干扰」时对照 |
| `firefox` | Playwright 自带的 Firefox | 等价于服务端把 `browser.engine` 配成 `firefox`，见下 |

也可以简写成 `msedge` / `google-chrome` / `ff` 这些别名；写了不认识的值会返回 `start 失败：无法识别的浏览器类型：xxx，可选值：auto / chromium / chrome / edge / firefox`。

**先看返回再干活**：`data.browser.type` 就是这次实际用的浏览器（`auto` 不会出现在这里，已经落成确定值），配合 `data.browser.chrome` / `userProfile` / `mode` / `profileDir` 一起看。`data.browser.note` 非空时说明服务替你做了退让（例如「没有找到本机安装的 Google Chrome，改用内嵌/Playwright 自带的 Chromium」）。

**什么时候换**：站点明确报「浏览器不支持」、页面白屏但换引擎就好、或者需要对照「同一页面在两个浏览器下的差异」时。换了浏览器**不保证**一定有救 —— 但比反复重试同一个浏览器划算。

**注意三件事**：

- **每个服务一种浏览器**：兼容配置直接复用；不同的 profile 或显示方式各用一个 Chrome。切换浏览器类型前，先结束任务并显式 `dsb --id <id> close --close-browser`。仅结束任务不会关闭浏览器。
- **换浏览器等于换一套登录态**：`chrome`／`chromium` 共用 `browser.profileDir` 那一份；`edge` 用它自己那份（`~/.config/browseruse/profiles/edge`）；`firefox` 的 profile 格式与 Chromium 系不通用。所以换过去之后，需要登录的站点要重新登一次（登录态会留在那份 profile 里，后续任务不用再登）。
- **`edge` 走的是「自己拉进程 + CDP」这条路**（`data.browser.mode` 是 `cdp`，和用用户自己的 Chrome profile 一样）：这样才能带着沙箱跑（实测 Edge 配上沙箱时，Playwright 的管道启动会让它启动即退出）。随之而来的差别：`set_credentials` 在这条路上不可用。页面触发的下载与其他浏览器一样落到 `~/Downloads/broswer`。
- **`edge` 这条路用的是浏览器自己的 UA**（含 `Edg/`）。内置 Chromium 会伪装成 Chrome 的 UA，本机 Chrome 与 Edge 都用各自的 UA —— 所以 UA 里出现 `Edg/` 才说明这次真的用上了 Edge。

## 用哪个引擎：Chrome 还是 Firefox（`browser.engine`）

默认 `chromium`：本机安装的 Google Chrome，没装才退回内嵌/Playwright 自带的 Chromium —— 与以前完全一致。服务端把 `browser.engine` 配成 `firefox` 时改走 `playwright().firefox().launchPersistentContext(...)`：Playwright 自带的那份 Firefox（版本由 Playwright 依赖决定），配同一份托管 profile。**`start` 时传 `browser=firefox` 是同一件事**（不用改服务端配置），引擎与浏览器类型的关系见上一节。

**什么时候需要切**：有的站点在 Chromium 下根本用不了。中国商标网统一身份认证（`sso.cnipa.gov.cn/am/`）的 SPA 会做开发者工具检测（disable-devtool 的 Performance 检测器），Chromium（本机 Chrome 与内嵌 Chromium 都一样）会走到空白页或 HTTP 400，而 Firefox 139 下同一流程能正常渲染出登录表单。切过去之后 `start` 的返回里 `data.browser.engine` 是 `firefox`、`data.browser.chrome` 与 `data.browser.userProfile` 都是 `false`、`mode` 是 `managed`。

**注意这几处与 Chromium 不同**（是引擎能力差异，不是配置错了）：

| 差别 | 说明 |
| --- | --- |
| `pdf` 命令 | 只有 Chromium 支持，Firefox 下会直接返回失败原因（提示换成 Chromium 系的浏览器：`browser=chrome` / `chromium` / `edge`），不要以为是自己参数写错了 |
| 用户自己的 Chrome profile | `browser.chrome.useUserProfile` 与 Firefox 无关，打开也不会被 Firefox 用上 |
| 启动参数 | 没有 `--no-sandbox`／`chromiumSandbox`／`--profile-directory` 这些 Chromium 概念，Firefox 下不传 |
| 本机装的 Firefox | 用不上：Playwright 的 Firefox 是打过补丁的构建（走 juggler 协议），`browser.firefox.path` 一般不需要配 |
| UA | **不覆写成 Chrome**：Firefox 的价值就在于它是 Firefox，UA 里会是 `Firefox/<版本>` |

`browser.engine` 是**浏览器级**配置：改了它之后，如果还有任务在跑，`start` 会明确报错而不是把别人的页签弄没；没有任务时也保留旧浏览器，必须显式关闭后才能切换引擎。登录态跟着 profile 走，**换引擎会换一套登录态**（Chromium 与 Firefox 的 profile 格式不通用），所以切过去之后需要重新登录一次。

- `id` 就是任务标识。`start` 时自己指定（例如用业务里的任务号），不传则自动生成雪花 ID。
- 每个任务有**自己的一组页签**：`get_tabs` / `data.tabs` / `switch_tab` 的索引只在这个任务的页签里数，别的任务的页签看不见也点不到。弹窗与 `new_tab` 开出来的新页签归开它的任务。
- **同一个 `id` 不能重复 `start`**：会返回 `start 失败：该 id 已经有正在运行的浏览器实例：1001，请先调用 close，或换一个 id`。要重来就先 `close` 再 `start`。
- `close` 在还有其他任务时只关本任务页签；最后一个任务结束时保留浏览器与页面，并移除任务监听和路由。新任务另开页签，不接管保留页或用户页。只有显式 `close --close-browser`、`shutdown` 或停止服务才释放浏览器及 profile。
- 实例本身只在内存里，服务重启后 id 失效（登录态在 profile 里，仍在）。
- `start` 的返回里有 `data.browser`：`type`（这次实际用的浏览器：`chrome`／`edge`／`chromium`／`firefox`）、`chrome`（是否用上了本机 Chrome）、`userProfile`（是否用上了用户自己的 profile）、`engine`、`mode`（`managed` = Playwright 的托管 profile，`cdp` = 服务自己拉进程再接上：用户自己的 Chrome profile 与 `edge` 都是这条）、`executable`、`profileDir`、`profileDirectory`、`headless`，以及服务替你做了退让时的 `note`。**`userProfile=false` 不代表未登录**：命名副本也会返回 false；以目标网站的实际登录状态为准，必要时请用户完成登录；**看到 `type` 不是你要的那个，先看 `note`**（见上节「用哪个浏览器」）。
- **`data.browser.profileSeenBefore` 与 `data.browser.profileNote` 描述本次浏览器启动时的目录来源**，不会因后续任务复用而改写，也不代表当前网站的登录状态：
  - `profileSeenBefore:false` → 启动前未发现既有内容；新建临时 profile 也返回 false。运行中完成登录后，后续任务可以复用登录状态；
  - `profileNote` 里出现「引擎从 X 切到 Y，登录态不通用」→ 换过引擎（Chromium ↔ Firefox 的 profile 格式不通用），需要重新登录；
  - `profileSeenBefore:true` → 发现既有目录或历史标记，是否已登录仍须核对网站；
  - `ephemeral:true` → 本次浏览器使用临时 profile，最后一个任务关闭时删除，不承诺跨浏览器启动保留登录态。

  实测踩过：服务端默认引擎被配成 `firefox`，而企业微信 / DNSPod / 腾讯云的登录态都在 **Chromium profile** 里，不知情直接 `start`（不传 `browser`）会起 Firefox，然后「所有站点都退登录了」。看这两个字段就不用事后回想。
- 服务没有鉴权，默认只监听本机；对外暴露前必须自行加访问控制。

> 登录态不跟着任务 ID 走，而是跟着共享 profile 走：换任务、换 id 都不影响。`userProfile=false` 时用的是托管 profile（`~/.config/browseruse/profiles/shared`），那份 profile 里的登录态是 agent 自己养起来的 —— 第一次登录之后同样会长期保留。

### 默认 profile 按服务端口隔离

CLI 启动的服务：默认端口 10049 保留 `.dsb-backend/profile`，其他端口使用 `.dsb-backend/profile-<port>`。直接启动 Java 的 Chrome CDP 默认目录为 `shared-default`（默认端口）或 `shared-<port>`，Edge 为 `edge` 或 `edge-<port>`。显式配置目录优先；同一服务的任务共享登录态，重启同一端口复用原目录。

### Linux 无 GPU 时的软件 WebGL（默认开启）

Linux 上 Chromium / 本机 Chrome / Edge 默认带 `--use-angle=swiftshader` 与 `--enable-unsafe-swiftshader`（配置项 `browser.chromium.softwareWebgl`，Linux 默认 `true`，其他平台默认 `false`）。原因：容器、Xvfb/VNC 等没有 GPU 的环境里 Chrome 可能拿不到 WebGL，`canvas.getContext("webgl")` 返回 `null`，Cloudflare Turnstile 会报 600010 / `No available adapters` 并让登录按钮保持 disabled。SwiftShader 用 CPU 渲染 WebGL；Firefox 不受影响。

- 关掉：`browser.chromium.softwareWebgl=false`。
- 自己接管：在 `browser.chrome.extraArgs` / `browser.edge.extraArgs` 里写 `--use-angle`、`--use-gl` 或 `--enable-unsafe-swiftshader`，dsb 就不再追加默认值。
- Playwright 持久化上下文与本机 Chrome/Edge 的 CDP 两条启动路径都读同一份参数，换浏览器不用分别配。

完整故障记录与验证方法见仓库 `docs/chromium-software-webgl.md`。
