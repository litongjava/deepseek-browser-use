# dsb

`dsb` manages browser tasks and sends JavaScript to the Playwright server. The client has no JavaScript engine. `dsb script ./file.js`, `dsb script -` (stdin), `dsb script -e '…'` and `dsb -e '…'` all use the `run_script` command.

```bash
dsb start
dsb -e 'await page.goto(browserUse.args.url); return await page.title()' --arg url=https://example.org
dsb -e 'return browserUse.help("getBrowserState")' --raw
dsb -e 'return (await browserUse.getRequests({failedOnly:true})).data' --out requests.json
```

Use `--state` to append final URL, title, tabs and indexed text; `--sensitive` for scripts that handle secrets. `--select` projects the result, `--summary` prints a short summary and `--out` stores data locally. Exit codes: **0** success, **1** transport/protocol failure, **2** server/script failure, **3** local usage error. Unknown action state is not permission to replay the script.

`DSB_BASE_URL` selects the backend; `DSB_TASK_ID` binds the task. `DSB_SERVER_TOKEN` supplies command authentication. Use `dsb --help` for lifecycle commands and [server scripts](../docs/server-script.md) for browser APIs.
