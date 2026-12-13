---
name: script-missing-task-hint
description: Preserve start or attach guidance for a sensitive Playwright script without a bound task instance.
---

## Symptom

With a reachable server but no instance for the requested task, `await page.title()` reported only `[redacted]` in sensitive mode. A refused connection is a separate transport failure.

## Cause

The Playwright step detects the missing instance before dispatch, but sensitive redaction removes its guidance along with the exception message.

## Fix

Record fixed advice only at that null-instance check for sensitive scripts. Reuse the original bridge error identity and step check from the new-tab hint. Ordinary failures already include the advice; copied errors must not inherit it.

## Verification

`ScriptNewTabHintTest` checks both modes, rethrows and copied errors. Isolated CLI and HTTP tests confirmed one hint for the missing instance, none for an offline server, and successful title reads on a bound in-memory page.
