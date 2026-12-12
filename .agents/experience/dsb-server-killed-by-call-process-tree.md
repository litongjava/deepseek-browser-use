---
name: 前台命令启动的后端随调用结束被杀
description: dsb server restart 返回健康后，下一条命令却报 connectex 拒绝连接，后端进程消失。
---

## Symptom

`dsb server restart --when-idle` 输出“服务已就绪”，紧接着 `dsb health` 也成功；但下一次 Bash 调用里 `dsb -e` 报 `dial tcp 127.0.0.1:10049: connectex: No connection could be made`。`dsb server status` 显示 pid 已不存在。

## Cause

自动编码工具的前台 Bash 调用结束时会终止整个进程树。`dsb server start/restart` 拉起的 java 是这次调用的子进程，调用一结束就被一并杀掉；服务本身没有 defects，日志里也没有异常退出记录。

## Fix

从脱离调用进程树的方式启动后端，例如让 `dsb server start` 在 detach 的后台 shell 中执行（本机已验证可跨调用存活）；或者在常驻终端里手动启动。启动后再执行需要浏览器的脚本。

## Verification

detach 启动后 `dsb server status` 的 pid 跨多次 Bash 调用不变，`dsb health` 返回 `health OK ... commit=b11f796`；随后 `dsb start` + `dsb -e '...'` 与 `dsb script -` 均成功返回页面标题。
