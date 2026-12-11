---
name: server-script-suggestion-cost
description: A misspelled browserUse member takes seconds even on a warm backend with no Playwright step.
---

## Symptom

On B3 an unknown `browserUse` member took 7.55 seconds wall time on an ephemeral task. An adjacent trivial script took 40 ms.

## Cause

The guest sort comparator recomputed two edit distances for each comparison across registry names and camel-case aliases. Timing the caught property access inside the guest measured 7490 ms without a browser call or failure snapshot.

## Fix

Compute one bounded distance per candidate in Java, then rank the scores. Independently, precompile the registry with the bindings and keep an unused engine ready; never recycle an engine that has run user code.

## Verification

The same typo still suggested `getBrowserState` first. On the deployed B4 backend it returned in 129 ms including the CLI and failure snapshot. Three warm loopback counter runs returned exactly one after one click, in 147–156 ms. These are local samples, not a network latency guarantee.
