---
name: script-new-tab-hint
description: Keep a fixed new-tab hint after sensitive script redaction without mistaking missing tasks or copied guest errors for scope refusals.
---

## Symptom

`await context.newPage()` failed before page creation. Ordinary output suggested generic lifecycle commands; sensitive output only reported `SCRIPT_CALL_FAILED` and `[redacted]`.

## Cause

The shared context is intentionally restricted. The same method and public error code can also appear when no task is bound. A guest can catch the refusal and copy its step and code to a different error.

## Fix

Mark the specific scope refusal on the server and associate the original JavaScript error with its bridge step by identity. Only append fixed `await browserUse.newTab()` advice after redaction when both match. Do not invoke the command automatically.

## Verification

`ScriptNewTabHintTest` covers normal and sensitive output, rethrow, copied errors, missing tasks and another denied member. An isolated CLI and HTTP comparison with in-memory pages confirmed zero creations on refusal and exactly one on explicit `browserUse.newTab()`.
