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

## Linux Chrome profile locks

`dsb close --close-browser` asks a locally managed Chrome process to exit cleanly and release its profile. Plain `dsb close` can retain the browser, so its lock is expected. After a crash, start the same managed profile normally (for example, `dsb start --profile work`). The server checks local ownership, host, PID and socket markers; Chrome itself replaces stale links at startup. Listing profiles never removes links.

Active, foreign or unrecognized locks still block startup. Explicit `--user-data-dir` paths, profile copying and deletion do not use this recovery path. Do not delete lock files while another process may be using the profile.

## Linux Chrome accessibility

New headed Google Chrome processes on Linux try to enable AT-SPI by default. Use `dsb start --browser chrome --display :77` or `await browserUse.start({browser:'chrome', display:':77'})`. The server also recognizes an inherited local X11 `DISPLAY` outside Wayland. Headless, remote displays, other browsers and attached sessions are unchanged.

The server checks Chrome's PID on the user's AT-SPI bus before reporting `data.browser.accessibility: true`. If detection or registration fails, ordinary startup continues with `false` and an `accessibilityNote`. Check desktop accessibility, the user runtime directory, session D-Bus and `/usr/bin/busctl` with JSON support. To require registration, pass `--accessibility` or `accessibility:true` with an explicit local display. To opt out, pass `accessibility:false`. Omission reuses a retained process as launched; conflicting explicit settings require a separate process. No desktop settings or input permissions are changed.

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
