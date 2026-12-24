# 客户端与任务

`dsb health` 看后端，`dsb start` 启动当前任务（不带 URL，导航用 `dsb -e 'await page.goto(...)'`；`start` 上的 `--url`/`--target-id` 仅用于 Android WebView `--adb` + `--package` 附着），`dsb close` 只关闭自己可释放的任务。多代理只分配一个页面所有者；先传递任务所有权，再操作。独立 CLI 用 `DSB_BASE_URL` 和 `DSB_TASK_ID`；不要把录制标签当任务 id。

`dsb script file.js`、`dsb script -` 和 `dsb -e '…'` 均在服务器运行；`--arg k=v` 传 `browserUse.args.k`（超出 JavaScript 安全范围的整数按字符串传入，长 ID 不会丢失精度），`--state` 返回最后的索引文本，`--out` 写本地结果，`--select` 做投影。认证用 `DSB_SERVER_TOKEN`。遇到缺少 `run_script` 的旧后端，安装并重启匹配版本；不要退回逐步执行。
