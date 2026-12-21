# 多步脚本与页面 JavaScript

把相依的观察、分支、操作和检查写入同一服务器脚本。页面 DOM 只能在 `page.evaluate` 的函数里访问；外层脚本有 `page`、`context`、`expect` 和 `browserUse`，没有 Node 文件或网络 API。

```js
await page.goto(browserUse.args.url);
const title = await page.title();
if (title !== browserUse.args.expected) throw Error('Unexpected page');
return await page.evaluate(() => document.querySelector('main')?.innerText);
```

用 `dsb script inspect.js --arg url=https://example.org --arg expected=Example`。提交或付费前需要授权；不要用页面脚本绕开可见页面上的限制。

断言等待页面状态，不重复动作。支持 `.not` 和最后一个选项参数 `{timeout: 毫秒数}`：

- `expect(locator)` 状态：`toBeVisible`、`toBeHidden`、`toBeEnabled`、`toBeDisabled`、`toBeEditable`、`toBeChecked`、`toBeFocused`、`toBeEmpty`、`toBeAttached`、`toBeInViewport`。
- `expect(locator)` 内容：`toHaveText`、`toContainText`、`toHaveValue`、`toHaveCount`、`toHaveAttribute`、`toHaveClass`、`toHaveCSS`。`toHaveAttribute('disabled')` 判断存在，`toHaveAttribute('title', /保存/)` 检查值。
- `expect(page)`：`toHaveURL`、`toHaveTitle`。例如 `await expect(page).not.toHaveURL(/login/)`。

`strict mode violation` 表示定位不唯一，报错可附上最多五个当前候选的标签、短文本和可见性。先用弹窗、表单、准确名称等缩小范围，只有明确目标顺序后才用 `.first()` 或 `.nth(i)`。页面已变化或步骤敏感时可能没有候选详情。

用 `dsb -e 'return browserUse.help("playwright")' --raw` 查询当前后端实际暴露的成员。`page.on/once/off` 支持 console、request、response、dialog 和 download；监听器随脚本结束而移除。定位、断言、URL 匹配可以用正则，例如 `page.getByRole('button',{name:/保存/i})`。Java 桥接支持 `i`、`m`、`s` 标志。`page.waitForTimeout(ms)` 最多等脚本的剩余时间；整段脚本默认 300 秒，用 `--timeout SEC` 调整。

`dsb -e 'return await page.locator("main").screenshot({path:"shots/main.png"})' --download-dir ./evidence` 返回服务端绝对路径 `path`、任务内路径 `relativePath`、字节数 `size` 和 `sha256`。可省略文件名自动命名；只接受任务目录下的相对路径，不接受绝对路径、`..` 或链接。同名旧图保留，新图另取唯一文件名，以回执为准。`--download-dir` 通过 HTTP 把本次脚本产生的截图和 PDF 按 `relativePath` 复制到客户端并核对大小和 SHA-256，不覆盖客户端已有文件。`page.pdf()` 的返回值仍是路径字符串。`setInputFiles` 使用暂存文件或内存文件内容。

失败回执先显示错误码、步骤和方法，再显示每步参数与耗时。不确定动作是否完成时先观察，不要重放。密码框输入和凭据字段会遮盖；脚本文本包含其他敏感值时使用 `--sensitive`。排查耗时才加 `--verbose`。
