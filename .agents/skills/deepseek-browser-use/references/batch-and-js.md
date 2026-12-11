# 多步脚本与页面 JavaScript

把相依的观察、分支、操作和检查写入同一服务器脚本。页面 DOM 只能在 `page.evaluate` 的函数里访问；外层脚本有 `page`、`context`、`expect` 和 `browserUse`，没有 Node 文件或网络 API。

```js
await page.goto(browserUse.args.url);
const title = await page.title();
if (title !== browserUse.args.expected) throw Error('Unexpected page');
return await page.evaluate(() => document.querySelector('main')?.innerText);
```

用 `dsb script inspect.js --arg url=https://example.org --arg expected=Example`。提交或付费前需要授权；不要用页面脚本绕开可见页面上的限制。

用 `dsb -e 'return browserUse.help("playwright")' --raw` 查询当前后端实际暴露的成员。`page.on/once/off` 支持 console、request、response、dialog 和 download；监听器随脚本结束而移除。`page.pdf()`、`page.screenshot()` 返回任务目录里的文件路径，`setInputFiles` 使用暂存文件或内存文件内容。

失败回执先显示错误码、步骤和方法，再显示每步参数与耗时。不确定动作是否完成时先观察，不要重放。密码框输入和凭据字段会遮盖；脚本文本包含其他敏感值时使用 `--sensitive`。排查耗时才加 `--verbose`。
