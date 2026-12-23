# Server-side browser scripts

## Design and wire contract

The CLI sends one `POST /playwright/command` with the bound task `id`, `method: "run_script"` and `params: {code, args, state, timeoutMs}`. There is no client interpreter and no fallback to replaying individual commands. For example:

```js
await page.goto(browserUse.args.url);
const button = page.getByRole('button', {name: 'Increment'});
if (await button.isVisible()) await button.click();
return await page.locator('#counter').innerText();
```

A page call without a time limit of its own, such as `page.title()` or `page.evaluate()`, is stopped after `browser.command.timeoutMs` (90 seconds by default, 0 = off), and the script gets an error saying that the effect is unknown. `waitFor*` calls and calls with an explicit `timeout` keep their own limit. `--timeout` still bounds the whole script.

**Engine:** [QuickJS4J](https://github.com/roastedroot/quickjs4j/tree/0.1.1), with string-in/string-out callbacks. Startup prepares one unused engine and compiles the bindings and registry catalog. A script takes the spare, starts preparation of its replacement, and closes its own engine on exit. No guest globals, callbacks or browser handles are recycled. `--verbose` reports engine preparation, time waiting for the spare, and guest time including its browser steps; preparation can overlap another request.

| Guest object | Intended surface |
| --- | --- |
| `browserUse` | `args`, `log`, `methods()`, `help(method?)`, `requests(filter)`, `run(method, params)` and named registry methods. Each snake_case name and its camelCase alias refer to the same function. `browser-use.d.ts` and the runtime use `CommandSchema.describe(CommandTable.names())`. |
| Playwright objects | The bridge dispatches public interface methods (not JVM implementation methods). Options use Playwright setters; returned pages, frames, locators, element handles and network objects remain callable. `page.$`, `$$`, `$eval`, `$$eval` and `goto` have their JS names. |
| `expect(locator)` | `toBeVisible`, `toBeHidden`, `toBeEnabled`, `toBeDisabled`, `toBeEditable`, `toBeChecked`, `toBeFocused`, `toBeEmpty`, `toBeAttached`, `toBeInViewport`, `toHaveText`, `toContainText`, `toHaveValue`, `toHaveCount`, `toHaveAttribute`, `toHaveClass`, `toHaveCSS` |
| `expect(page)` | `toHaveURL`, `toHaveTitle`. Both kinds of assertion support `.not` and retry observations, never actions. |
| events / network | `page.on/once/off` for console, request, response, dialog and download. Callbacks execute in the script VM, including async callbacks; listeners are removed at script exit. `route/unroute`, `waitForRequest/Response`, `page.request` and `context.grantPermissions` are available. Use a secure origin for clipboard read/write. |

**Generated member reference:** `dsb -e 'return browserUse.help("playwright")' --raw` prints the Markdown list from the deployed bridge. Maven generates the same `playwright-members.md` beside `browser-use.d.ts` under `playwright-server/target/classes/server-script/`. This is a member list, not a promise of every Node overload. `setInputFiles` takes a staged file or `{name,mimeType,buffer}` (byte array or base64). `pdf` and `screenshot` return new task-local artifact paths. `waitForTimeout(ms)` cannot exceed the remaining script timeout. `context.newPage()` takes no arguments and returns a tab owned by this task; `page` stays on the current tab. Other shared browser/context lifecycle, arbitrary host paths, CDP sessions and callbacks without a guest adapter are not exposed.

```js
const save = page.getByRole('button', {name: 'Save'});
await expect(save).toBeEnabled({timeout: 3000});
await expect(save).not.toHaveAttribute('disabled');
await expect(save).toHaveClass(/primary/);
await expect(save).toHaveCSS('opacity', '1');
await expect(page).not.toHaveURL(/login/);
```

`toHaveAttribute(name)` checks existence, including an empty value. Supply a string or a regular expression to check the value. Unknown assertions list supported members; wrong targets report the required type. Count and state failures can report numeric or known state values, not raw assertion logs. On a strict locator failure the script may show up to five current matches (tag, short text if safe, visibility). This is a read-only snapshot, not a retry. Narrow the locator, e.g. to a dialog; use `.first()` only when order identifies the intended result. Sensitive scripts omit the previews.

**Switching external CDP targets:** `attach` refuses to overwrite an existing task by default. To switch devices, use one script to return `await browserUse.attach({endpoint: browserUse.args.endpoint, replace: true})` and a **new script** for page operations. Optionally pass `targetId` or an exact `url`. Only an external attachment on this task can be replaced. A connection or target selection failure keeps the old binding. On success `data.replaced` reports whether a previous connection was released; the external host and its pages stay open. Alternatively, explicitly `await browserUse.close({})` before `await browserUse.attach({endpoint})`; unlike replacement this drops the old connection even if attachment fails.

The task controller owns the whole script. Registry calls still use the HTTP command validators and evidence rules. The `page` root follows the current task tab; returned object references last only for this invocation. Browser code in `page.evaluate` runs in the page, not in the outer QuickJS VM.

**Limits:** 300 seconds by default, a maximum of 200 dispatched steps, 64 MiB of WASM linear memory, bounded host input/output. No inherited mounts, environment, process API or sockets. Reject recursive scripts and prevent containers from resetting the budget. A timeout or command cancellation must stop guest execution, not merely abandon a Java future. Never repeat an action to recover its result. If browser work remains in flight, keep the task reserved until its worker exits.

**Result:** JSON return value, step count and summaries (`method`, `ok`, `ms`). With `state`, also return URL, title, tabs and indexed text. On uncaught failure include the failed step and code, redacted parameters and partial log. `failureScreenshot: true` (CLI `--failure-screenshot`) requests a task-local PNG of a uniquely resolved visible locator; it is skipped for sensitive scripts. Observe failure state only if safe; do not issue another browser command when an earlier action is still in flight. Script source, args and arbitrary results are omitted from automatic command traces. Browser methods may still write their documented state and screenshot artifacts.

**Screenshot lifetime (`run_script.params`):** Playwright screenshots without a path, including failure captures, are temporary. Named screenshots are deliverables unless the host sets `temporaryScreenshots:true`. Override either default per capture with `page.screenshot({path:'report.png', temporary:false})` (also locator and element handle). A temporary capture gets a generated name; use `data.artifacts[].path` rather than guessing. Receipts include `temporary` and, for temporary files, `managed`. PDFs are unchanged. `sensitive:true` rejects screenshot calls and suppresses automatic screenshots and image attachments.

`attachImages:true` optionally returns the last two eligible Playwright captures (each at most 4 MiB) in `data.images` on successful non-sensitive scripts. Entries contain `mimeType`, standard base64 `data`, `size` and `sha256`, taken from the capture bytes, not filenames or `data.result`. Do not treat arbitrary script results as trusted image attachments.

On browser start, at most hourly, the server expires managed temporary screenshots older than 24 hours (`browser.data.retentionDays` can extend this). This also covers newly generated automatic state and default command screenshots. Preview eligible files with `cleanup` parameters `{"scope":"screenshots","olderThanHours":24,"dryRun":true}`; only explicit `dryRun:false` deletes them. The `files` list is capped at 100; check `truncated`. This scope skips active tasks, links, unmarked, replaced or changed files. Cleanup requires user extended attributes, Unix link counts and secure directory operations; unsupported filesystems retain the files. Legacy `cleanup` scopes `data` and `all` are broad, **not** safe substitutes.

**Trust boundary:** scripts are trusted automation with the privileges of the selected backend, not tenant isolation. Protect the command endpoint on non-loopback listeners with a bearer token, including indirect dispatch via batches or recipes. Do not use a request's Host or forwarded headers to decide whether the server is local. Default to a loopback listener. Do not expose page artifacts or the legacy HTTP endpoints to an untrusted network.

Failures print `error CODE at step N METHOD: message`, followed by the timed step log, a guest frame when available and compact state when safe. The server keeps the failure message once. Use `--verbose` for VM and execution diagnostics. Password input and credential keys are masked; use `--sensitive` for secrets embedded in unstructured text or script literals. Uncertain actions must be observed, not retried.

The backend listens on `127.0.0.1:10049` by default, including when a home `.env` is present. Set `DSB_SERVER_TOKEN` on both the server and the CLI for authenticated access. If explicitly starting the jar with a non-loopback `--server.address`, use a trusted TLS connection or a local tunnel: a bearer token is not encryption.

Register a wait before the triggering action: `const pending = page.waitForResponse(r => r.status() === 201); await page.getByText('Save').click(); const body = await (await pending).json();`. These waits belong to the page they are called on, including a popup or a tab from `context.newPage()`. Script waits and `browserUse.requests()` share the task recorder and use request IDs, not URLs, for response bodies. A script route callback must choose `fulfill`, `abort` or `continue`; its page-scoped handler is removed at script exit. Use registry routes for persistent task rules. See the generated [full registry and parameter list](../.agents/skills/deepseek-browser-use/references/parameters.md).

The Maven `process-classes` phase generates `playwright-server/target/classes/server-script/browser-use.d.ts` from the registry. The same text is available from the running server with `dsb -e 'return browserUse.help()' --raw`. For a single method, `browserUse.help('getBrowserState')` and `browserUse.help('get_browser_state')` are equivalent.

**Local measurements, not a benchmark:** B3 took 1543.6 ms on first use with final page state. In B4 (`326c41b`), navigation, click and text read returned `1` in 156, 148 and 147 ms end-to-end (visible ephemeral CDP Chrome, warm, loopback, no final state). Spare acquisition was 0 ms in each sample. The B3 typo `getBrowserStte` spent 7490 ms inside suggestion ranking alone; B4 took 129 ms end-to-end including failure state. To run the member table and probes against a deployed backend, start an owned ephemeral Chrome task and run Maven in `playwright-server` with `-Dtest=LiveBridgeTest -Ddsb.live.id=<id> test`, then close that task.

`dsb script -` reads UTF-8 source from stdin. Use `--arg key=value` for scalars or JSON and `--arg-file key=path` for a local UTF-8 argument file. `--out` saves the returned value, not the transport envelope. The exceptions to the slim command list are `last`, `history` and `report`: these read the client's own evidence directory, which the server cannot access. `dsb diagnose --cancel COMMAND_ID` reaches the controller without acquiring the busy script's task. `dsb upload --list/--delete` manages staged files. `dsb start --adb SERIAL --package PKG` manages a local Android forward and attaches through a server script; `dsb close` releases that forward. Script-level replacement does not manage ADB forwards.

To test the new locator assertions against an **owned disposable test page**, run `mvn -Dtest=LiveAssertionsTest -Ddsb.live.id=<id> test` in `playwright-server`. This overwrites the test page content and checks both outcomes for each matcher.
