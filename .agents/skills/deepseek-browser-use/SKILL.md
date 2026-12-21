---
name: deepseek-browser-use
description: 使用 dsb 操作可见浏览器、读取网页、填表、验证网页、测试 CDP WebView 或查询网页数据。复用宿主绑定；页面操作写成服务器执行的 Playwright 风格 JavaScript。
---

# 浏览器操作

仅用 `dsb`。一项任务只有一个浏览器操作者；复用宿主绑定，不要重复分配 id。不确定是否已生效，先观察，绝不重放提交、发送或支付。查询不授权登录或下单。用户已授权登录，并给了邮箱访问权限或邮箱已在这个浏览器登录时，用 `context.newPage()` 打开邮箱的最新验证邮件，核对发件人、网站和时间后点击链接或填写邮件里的验证码；网站在等邮件验证码时不要改用密码等其他方式。短信或验证器的验证码请用户直接发到对话里，收到后立即填入当前页面，不要让用户自己输入或重发。人机验证、安全密钥、未授权的支付等确实需要人工时，保留可见页面，调用 `browserUse.requestHumanInput` 并立即在对话中通知用户、等待回复。

## 一次写多个步骤

每次调用都要等一次模型回复，所以把已能预料的步骤写进同一段脚本，不要一个动作一次调用：

1. **先看全。** 一次返回要用到的控件：角色、名称、是否勾选。只返回需要的字段，不要用 `head -c` 截断整页输出再重看。
2. **再连续操作。** 用 `getByRole`/`getByLabel` 定位，依次填写、勾选、翻到下一步，中间用 `expect` 等页面就绪，最后返回核对结果。序号点击在页面变化后会失效，不适合连续操作。
3. **只在需要判断时分开。** 人机验证、弹窗内容未知、不可撤销的提交或付款前停下来看结果。登录可以写成一段，直到网站要验证码为止。
4. **只操作当前这一步。** 输入框可能存在但被遮住，用 `:visible`；有弹窗时在弹窗里定位，背景页常有同名按钮。

```js
for (const name of browserUse.args.permissions) await page.getByRole("checkbox", {name}).check();
await page.getByLabel("Name").fill(browserUse.args.name);
await page.getByRole("button", {name: "Continue"}).click();
await expect(page.getByRole("heading", {name: "Summary"})).toBeVisible();
return await page.getByRole("main").innerText();
```

脚本里的调用出错即抛出，可用 `try/catch` 或 `.catch()` 处理可选步骤。复选框被样式层遮住时点它的标签文字。用 `await expect(button).toBeEnabled()`、`await expect(field).not.toBeEmpty()` 等待状态；完整断言见 [脚本参考](references/batch-and-js.md)。严格匹配报错时根据候选缩小范围，不要盲选第一项。

切换本任务的外部 WebView 时，单独执行 `return await browserUse.attach({endpoint: browserUse.args.endpoint, replace: true})`，宿主工具传 `ensure_page:false`。确认新目标后另起脚本操作页面。连接失败保留原绑定，不替换自管浏览器。详见 [外部接入](references/desktop-testing.md)。

## 选择 dsb 入口

宿主提供支持 `code` 的 dsb `Browser` 工具且允许使用时，直接传 `dsb -e` 的 JavaScript，例如 `Browser({code:"await page.goto(browserUse.args.url); return await page.title()", args:{url:"https://example.org"}, state:true})`。按需工具先加载。查看工具说明里的 `Task binding`；未绑定也可直接发页面代码，工具会等待本地后端就绪、绑定或复用任务，缺少页面时启动可见浏览器。不要先执行 Bash、读日志或试探绑定。手动 `start`、`attach`、`close` 或仅查帮助时传 `ensure_page:false`。不要并用两个入口控制同一任务。

## 独立 CLI 核心循环

1. **确认服务。** `dsb health`（宿主会回收进程树时给命令工具传 `detach: true`，避免自动拉起的后端随调用退出）。仅在任务未启动时 `dsb start`。不要覆盖用户的 profile 或关闭其他任务。
2. **导航并观察。** `dsb -e 'await page.goto(browserUse.args.url); return await page.title()' --arg url=https://example.org --state`。
3. **按语义定位。** `dsb -e 'const b=page.getByRole("button",{name:"Continue"}); if(await b.isVisible()) await b.click()' --state`。
4. **验证业务结果。** `dsb -e 'await expect(page.locator("#status")).toHaveText("Saved"); return await page.locator("#status").innerText()'`。只有页面的业务后置条件才证明成功。
5. **提取数据。** `dsb -e 'return await page.evaluate(() => Array.from(document.querySelectorAll("tbody tr"), r => r.innerText))' --out rows.json`。保留来源、观察时间、未知值和覆盖范围。
6. **使用注册方法。** `dsb -e 'return (await browserUse.getRequests({failedOnly:true})).data'`。较长脚本用 `dsb script file.js --arg key=value`；每次调用只有一个 HTTP 命令，不要拆分为逐步网络往返。
   `const r=await browserUse.getTitle()` 后，`return r` 读 `.data.title`，`return {r}` 读 `.r.data.title`；`--state` 时路径前加 `.result`。
7. **查参数。** `dsb -e 'return browserUse.help("get_browser_state")' --raw`。`page`、locator 和 `expect` 使用 Playwright 命名；注册方法的 snake_case 和 camelCase 指向同一函数。失败时读步骤号和现场状态，不要把未确认的动作当作未执行。

Playwright 动作默认 6.5 秒，持续遮挡会提前报出阻挡元素；显式超时、导航和等待不变。`setTimeout`/`clearTimeout` 受脚本剩余时间限制；脚本可直接用 `URL` 和 `URLSearchParams`；其他页面全局变量写在 `page.evaluate` 内。点击前 `const pending=page.waitForEvent('popup')`，点击后 `await pending`；注册点击的 `expectPopup` 也可返回 `sameTabNavigated` 和 `urlAfter`，不要重击。

## 常用 browserUse 签名速查

以下省略 `browserUse.`，只列常用参数；`?` 表示可选，返回命令响应（数据在 `.data`）。

```text
get_browser_state({includeElements?, screenshot?})    go_to_url({url})
get_url({})                                         get_title({})
get_tabs({})                                        switch_tab({pageIndex})
new_tab({url?})                                     wait_for_text({text, timeoutMs?})
click_element_by_index({index})                     click_element_by_text({text})
input_text({index, text})                           input_text_by_label({label, text})
get_form_state({})                                  extract_markdown({selector?})
get_requests({filter?, failedOnly?, limit?})         get_response_body({requestId})
wait_for_response({urlPattern, timeoutMs?})          grant_permissions({permissions, origin?})
execute_js({body, vars?})                           list_methods({})
```

任务专属详情见 `references/`：环境与启动看 `setup.md`，命令与参数看 `commands.md`、`parameters.md`，复杂数据核对看 `web-data.md`，站点细节按需读 `cases/`。用完仅关闭自己启动、且不需要保留的任务。
