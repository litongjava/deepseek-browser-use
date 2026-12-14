---
name: script-page-wait-for-function-help
description: Explain the page.waitForFunction handle and synchronous failure path in both generated script references.
---

## Symptom

Chaining `.catch()` after a successful `page.waitForFunction()` can fail at `jsHandle.catch`. The old generated signature gave no guidance on arguments or return type.

## Cause

Without event callbacks the bridge returns a handle or throws synchronously. The handle proxy forwards `.catch()` as a method call, not a Promise rejection handler.

## Fix

Share the page-specific signature and example between the declaration and member reference. Use `null` before third-position options when no argument is needed, `await` in `try/catch`, and `dispose()` in `finally`.

## Verification

`BridgeContractTest` checks both references and runs the generated example. An isolated CLI and HTTP probe with a simulated page verified success, timeout, cleanup after read failure and unchanged chain rejection.
