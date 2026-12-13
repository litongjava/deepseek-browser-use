# deepseek-browser-use

Playwright browser automation with a Java 21 backend and a small Go client, `dsb`. A script runs in the backend's embedded QuickJS VM: three browser actions and a branch take one command request, not four round trips. Browser tasks can launch a headed Chromium browser or attach to a Chromium debug endpoint. Each task has one active command owner.

## First script

```bash
dsb health
dsb start
dsb -e 'await page.goto(browserUse.args.url); return await page.title()' --arg url=https://example.org --state
```

When an agent host supplies a browser task, reuse its binding. Do not allocate a new task or repeat its id. Standalone callers reuse `DSB_TASK_ID` across invocations; `DSB_SESSION` is a recording label, not a browser task. Close only tasks you own with `dsb close`.

Write longer programs in files and use `dsb script ./inspect.js --arg key=value`. Call Playwright-style methods on `page`, `context`, locators and `expect`. Registered commands are available under `browserUse`; snake_case and camelCase names are aliases, not different implementations:

```js
const snapshot = await browserUse.getBrowserState({includeElements: true});
return snapshot.data;
```

`return snapshot` keeps the command envelope (`.data`); `return {snapshot}` nests it (`.snapshot.data`). With `--state`, prefix either path with `.result`.

Playwright actions default to 6.5 s and report the blocking state; stable covers can fail sooner. Explicit timeouts, navigation and waits are unchanged. Use `setTimeout`/`clearTimeout` within the script deadline and page globals inside `page.evaluate`. Arm `page.waitForEvent('popup')` before clicking, then await it. Registry `expectPopup` also reports `sameTabNavigated` and `urlAfter`; don't repeat the click.

`browserUse.methods()` returns the live registry schema. `browserUse.help()` returns TypeScript declarations; pass a method name for a short signature. See **[Server scripts](docs/server-script.md)** for the API, limits, failure reports and trust boundary.

## Components and operations

| Path | Purpose |
| --- | --- |
| `playwright-server/` | Java service, command registry, browser task controller and QuickJS host |
| `dsb/` | Go CLI: lifecycle, server management, uploads and script requests |
| `.agents/skills/deepseek-browser-use/` | Canonical browser skill and site-specific references |
| `scripts/` | Build, start, install, test and managed-skill synchronization tools |

Use `dsb server status` to inspect the configured backend, `dsb server --help` for management options, and `dsb diagnose` for task diagnostics. Upload local files with `dsb upload <path>` before referring to their server artifact in a script. `dsb --help` is the list of CLI commands; it is intentionally much shorter than the browser method registry.

The default listener is loopback. Do not expose a private browser session publicly. Remote command access requires a configured bearer token and a trusted transport. Server scripts are not a multi-tenant security boundary.

Build the Go client in `dsb/` with `go build .`; build the backend with `dsb server build --repo-dir <checkout>`. Updating a client does not replace a running JVM: restart the service before using new registry methods. See the [Go CLI reference](dsb/README.md).
