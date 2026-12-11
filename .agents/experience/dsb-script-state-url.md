---
name: dsb-script-state-url
description: Verify the current URL in a dsb script without assuming compact state includes data.url.
---

## Symptom

A script rejected its own `about:blank` fixture immediately after a successful DOM injection and state read.

## Cause

The script required `state.data.url`. The running backend's compact state had `tabs` and `text` but no top-level `url` in `data`.

## Fix

Read `location.href` through `await dsb.js(...)` when the actual page URL is a precondition. Do not repeat a click to compensate for a missing observation field.

## Verification

In a new visible task, the page returned `about:blank` and a zero counter before the click. One selector click changed the counter to one; page readback verified both the counter and the URL. The task was then released without stopping the backend.
