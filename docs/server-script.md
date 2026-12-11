# Server-side browser scripts

## Design and wire contract

The CLI sends one `POST /playwright/command` with the bound task `id`, `method: "run_script"` and `params: {code, args, state, timeoutMs}`. There is no client interpreter and no fallback to replaying individual commands. For example:

```js
await page.goto(browserUse.args.url);
const button = page.getByRole('button', {name: 'Increment'});
if (await button.isVisible()) await button.click();
return await page.locator('#counter').innerText();
```

**Engine choice:** [QuickJS4J 0.1.1](https://github.com/roastedroot/quickjs4j/tree/0.1.1), Maven `io.roastedroot:quickjs4j:0.1.1`. This release packages QuickJS compiled from WASM to JVM bytecode using Endive 1.1.0. It exposes string-in/string-out host callbacks and enables Javy's Promise job loop. No JNI, Node subprocess or JVM reflection bridge is needed. The engine jar itself is about 738 KiB, excluding dependencies. Use a fresh engine per invocation; share neither guest globals nor callbacks across tasks. GraalJS and Rhino are not needed if the bounded engine passes the integration checks. No cold-start latency claim is made without a measurement.

| Guest object | Intended surface |
| --- | --- |
| `browserUse` | `args`, `log`, `methods()`, `help(method?)`, `requests(filter)`, `run(method, params)` and named registry methods. Each snake_case name and its camelCase alias refer to the same function. `browser-use.d.ts` and the runtime use `CommandSchema.describe(CommandTable.names())`. |
| `page` | goto, reload, goBack, waitForURL, waitForLoadState, title, url, content, screenshot, evaluate, keyboard and mouse |
| `page` / locator / frameLocator | locator, getByRole, getByText, getByLabel, getByPlaceholder, getByTestId, frameLocator |
| locator | click, dblclick, fill, type, press, check, uncheck, selectOption, hover, textContent, innerText, inputValue, getAttribute, isVisible, isEnabled, count, nth, first, last, filter, all, waitFor |
| `expect(locator\|page)` | toBeVisible, toBeHidden, toHaveText, toContainText, toHaveValue, toHaveCount, toHaveURL, toHaveTitle; retry observations, never actions |
| network / clipboard | waitForRequest, waitForResponse, response status/headers/json/text, route/unroute, context.grantPermissions; clipboard read/write inside page.evaluate in a secure browser context |

The task's existing command controller owns the whole script. Named registry calls and `browserUse.run` use the same validator, dispatch, task binding, compact projection and evidence rules as HTTP. The Playwright shim resolves against the task's current page. Do not give the guest Java objects; pass only JSON and task-scoped locator descriptions. Browser code in `page.evaluate` runs in the page, not in the outer QuickJS VM.

**Limits:** 300 seconds by default, a maximum of 200 dispatched steps, 64 MiB of WASM linear memory, bounded host input/output. No inherited mounts, environment, process API or sockets. Reject recursive scripts and prevent containers from resetting the budget. A timeout or command cancellation must stop guest execution, not merely abandon a Java future. Never repeat an action to recover its result. If browser work remains in flight, keep the task reserved until its worker exits.

**Result:** JSON return value, step count and summaries (`method`, `ok`, `ms`). With `state`, also return URL, title, tabs and indexed text. On uncaught failure include the failed step and code, redacted parameters and partial log. `failureScreenshot: true` (CLI `--failure-screenshot`) requests a task-local PNG of a uniquely resolved visible locator; it is skipped for sensitive scripts. Observe failure state only if safe; do not issue another browser command when an earlier action is still in flight. Script source, args and arbitrary results are omitted from automatic command traces. Browser methods may still write their documented state and screenshot artifacts.

**Trust boundary:** scripts are trusted automation with the privileges of the selected backend, not tenant isolation. Protect the command endpoint on non-loopback listeners with a bearer token, including indirect dispatch via batches or recipes. Do not use a request's Host or forwarded headers to decide whether the server is local. Default to a loopback listener. Do not expose page artifacts or the legacy HTTP endpoints to an untrusted network.

The backend listens on `127.0.0.1:10049` by default, including when a home `.env` is present. Set `DSB_SERVER_TOKEN` on both the server and the CLI for authenticated access. If explicitly starting the jar with a non-loopback `--server.address`, use a trusted TLS connection or a local tunnel: a bearer token is not encryption.

Register a wait before the triggering action: `const pending = page.waitForResponse(r => r.status() === 201); await page.getByText('Save').click(); const body = await (await pending).json();`. Script waits and `browserUse.requests()` share the task recorder and use request IDs, not URLs, for response bodies. A script route callback must choose `fulfill`, `abort` or `continue`; its page-scoped handler is removed at script exit. Use registry routes for persistent task rules. See the generated [full registry and parameter list](../.agents/skills/deepseek-browser-use/references/parameters.md).

The Maven `process-classes` phase generates `playwright-server/target/classes/server-script/browser-use.d.ts` from the registry. The same text is available from the running server with `dsb -e 'return browserUse.help()' --raw`. For a single method, `browserUse.help('getBrowserState')` and `browserUse.help('get_browser_state')` are equivalent.

**Local measurement (one sample, not a benchmark):** on an isolated loopback server, navigation to a local counter, one click and reading the value returned `1` in one script request (1543.6 ms including first VM use and final page state). The prior CLI returned `1` in three requests (193.7 ms, warm browser, no final snapshot). This demonstrates fewer round trips, not a wall-clock speedup. A separate routed HTTP 201 fixture verified matching by request ID and a real clipboard write/read in both CDP Chrome and Playwright-launched Chromium.

`dsb script -` reads UTF-8 source from stdin. Use `--arg key=value` for scalars or JSON and `--arg-file key=path` for a local UTF-8 argument file. `--out` saves the returned value, not the transport envelope. The exceptions to the slim command list are `last`, `history` and `report`: these read the client's own evidence directory, which the server cannot access. `dsb diagnose --cancel COMMAND_ID` reaches the controller without acquiring the busy script's task. `dsb upload --list/--delete` manages staged files. `dsb start --adb SERIAL --package PKG` manages a local Android forward and attaches through a server script; `dsb close` releases that forward.
