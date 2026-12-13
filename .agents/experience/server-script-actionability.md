---
name: server-script-actionability
description: Diagnose a script click that reports only a Playwright timeout without replaying the click.
---

## Symptom

Hidden, disabled, moving and covered targets all return the same timeout line.

## Cause

Playwright places actionability evidence below the timeout in its call log. A timeout can also occur after input was sent, while navigation is pending.

## Fix

Extract known reasons before shortening the message; never copy the raw log. Check covers by hit-testing the target document, including shadow roots. Compare actual nodes and geometry before stopping early. Never dispatch input as a diagnostic probe.

## Verification

On a loopback fixture in an isolated visible browser, a stable dialog was identified by state index, role and name with zero clicks. Removing it after two seconds let the target receive exactly one click. `LiveBridgeTest.localActionOutcomes` exercises both cases on an owned task.
