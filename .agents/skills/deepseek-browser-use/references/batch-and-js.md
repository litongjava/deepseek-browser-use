# 多步脚本与页面 JavaScript

把相依的观察、分支、操作和检查写入同一服务器脚本。页面 DOM 只能在 `page.evaluate` 的函数里访问；外层脚本有 `page`、`context`、`expect` 和 `browserUse`，没有 Node 文件或网络 API。

```js
await page.goto(browserUse.args.url);
const title = await page.title();
if (title !== browserUse.args.expected) throw Error('Unexpected page');
return await page.evaluate(() => document.querySelector('main')?.innerText);
```

用 `dsb script inspect.js --arg url=https://example.org --arg expected=Example`。提交或付费前需要授权；不要用页面脚本绕开可见页面上的限制。
