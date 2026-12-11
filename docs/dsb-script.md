# dsb script：一次 CLI 调用完成有分支的浏览器步骤

固定的命令列表用 `dsb batch`；只在页面中读 DOM 用 `dsb js`。当下一条**服务端命令**取决于上一条的结果时，用 `dsb script check.js`，或从标准输入执行 `dsb script -`。这是一次 CLI 调用，不是一次 HTTP 请求。

```js
// check.js：dsb script check.js --arg text=Inbox --select matched
const page = await dsb.state({includeElements: false});
if (!page.data.text.includes(dsb.args.text)) {
  return {matched: false};
}
const count = await dsb.js("document.querySelectorAll('article').length");
dsb.log('articles:', count);
return {matched: true, count};
```

| API | 契约 |
| --- | --- |
| `await dsb.run(method, params = {})` | 对当前任务调用一次方法，返回解析后的服务端信封（`ok`、`code`、`data` 等），不解析 CLI 的显示文本。参数是 JSON 对象，不展开 `@file`。 |
| `await dsb.state(opts = {})` | `get_browser_state` 的简写，返回信封。默认不截图、不画高亮；`opts` 为服务端参数。 |
| `await dsb.js(code)` | 在**页面**执行 `execute_js`，返回 `data.result`，无值时返回 `null`。外层脚本不在页面中执行。 |
| `dsb.log(...values)` | 日志写 stderr，不污染结果。不要把秘密写进日志。 |
| `await dsb.sleep(ms)` | 等待 0–30000 毫秒的整数时长，受剩余总时限约束。 |
| `dsb.args` | 可重复的 `--arg k=v`，值的解析规则同 `-p`，不会执行参数中的代码。 |

`return` 指定最终值；没有顶层 `return` 时，采用 QuickJS 的脚本完成值（通常是最后一个表达式）。结果必须可 JSON 序列化；无值输出 `null`。默认 stdout 是该值的 JSON，不套一层 `data`。`--select` 从返回值根节点取字段，缺失默认退出 3；`--out result.json` 保存完整值，即使同时指定投影。`--summary` 只打印有界单行摘要。

方法失败会拒绝 Promise，`catch (e)` 可以读取 `e.code`、`e.message` 和 `e.step`。步骤号从 1 起，统计方法调用和 sleep；尚未开始是 0。语法错误、未捕获的异常、超时或资源耗尽退出 2，在 stderr 报告步骤。运行时不重放请求。超时不撤销已派发的点击或提交；先回读业务状态，不要重跑整个脚本。

## 客户端设计与边界

- 引擎为 [QuickJS-ng WASM](https://github.com/Gaurav-Gosain/quickjs/tree/65b9e11b7e4c)（Go 模块 `github.com/Gaurav-Gosain/quickjs`，`v0.0.0-20251229184449-65b9e11b7e4c`），由 `github.com/tetratelabs/wazero v1.11.0` 在进程内执行。只导入模块提供的 WASM 资源，由 dsb 配置运行时的取消和内存上限。无需 cgo、Node、外部 JS 解释器或服务端修改。
- 每次调用新建 VM，无文件系统挂载、环境变量、模块加载器、子进程或网络 API。浏览器能力仅来自 `dsb` 方法；这些方法仍有当前后端与任务的权限，不能把不可信脚本当成只读脚本。脚本不得改变客户端目标或任务绑定。
- `--timeout` 是**总时限**（秒，默认 300），覆盖 JS、Promise、sleep 和请求等待。每次最多 200 步，QuickJS 堆上限 32 MiB，WASM 线性内存上限 64 MiB。没有可运行工作却仍未解决的 Promise 会报错，不会空转等待。
- 复用 CLI 的目标发现、任务 ID、响应模式和逐命令脱敏留档。`--sensitive` 标记每个请求；显式结果和 `--out` 仍包含脚本返回的原值。`last` 是最后一个后端回执，不是脚本的聚合结果。脚本需要已运行的服务，不自动拉起或重试。

## 本地可见浏览器验收

在已有服务的独立有头任务中，打开 `about:blank`，用 `dsb.js` 放置按钮和计数器。点击前从 DOM 读到 `count: 0`，调用一次 `click_element_by_selector` 后，脚本返回 `{"url":"about:blank","count":1}`。随后只关闭该任务，未停止服务。此处用页面的 `location.href` 核对地址：实际精简状态回执有 `data.tabs` 和 `data.text`，没有顶层 `data.url`。
