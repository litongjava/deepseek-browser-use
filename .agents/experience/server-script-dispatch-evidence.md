---
name: server-script-dispatch-evidence
description: run_script reports an unknown action for rejected artifact paths or failed Playwright observations.
---

## Symptom

A rejected absolute screenshot path or failed locator text read can block the next command as if a click might have happened.

## Cause

The script marked dispatch before validation and for every observation. Each step, including the automatic failure snapshot, shared and replaced the same execution status.

## Fix

Mark dispatch after overload and artifact validation, before invoking a potentially mutating API. Keep fixed observations separate from actions. Track unresolved and completed actions across the script. Never infer safety from error text or JavaScript source.

## Verification

`ServerScriptDispatchTest` runs the script VM against proxy Playwright objects and a stub snapshot. It checks validation failures, locator reads, prior clicks, and caught and uncaught evaluation errors, including the final `execution` fields and actual call order.
