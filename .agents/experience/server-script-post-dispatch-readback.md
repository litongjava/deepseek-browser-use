---
name: server-script-post-dispatch-readback
description: A text click navigates once, but dsb takes about 30 seconds to return after the target disappears.
---

## Symptom

The destination loads immediately and the click counter increments once. A click by text still takes about 30 seconds, unlike a click by index on the same button. A field that removes itself on input can cause the same delay after `clear_text`.

## Cause

`TextHit.cleanup()` used `Locator.evaluate()` in a `finally` block. Playwright waited for the old marker in the new document. `Locator.inputValue()` and single-element fallback probes also wait for a match, even if the action that removed it already succeeded. Checking `count()` first still leaves a race.

## Fix

Use `evaluateAll()` for optional cleanup and readback. An empty match list needs no cleanup and provides no value to report. Keep action timeouts and explicit waits unchanged; do not repeat the action.

## Verification

On a private packaged server, `LiveBridgeTest` recorded one click and `/changed` for text, label and selector. `clearGone` observed the clear event, no remaining input and no readback value. All four finished in under three seconds each.
