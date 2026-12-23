---
name: server-script-message-limit
description: Distinguish oversized step replies from final results behind a generic Script engine stopped error.
---

## Symptom

An oversized page evaluation response or script result reports only IllegalArgumentException.

## Cause

The VM enforces a 1 MiB message limit at several boundaries, but its outer error handler dropped the failing boundary. The previous successful step is not evidence of the failing call.

## Fix

Track the boundary and only the in-flight request. Report registered methods, bounded script line numbers and type names, not error text or argument values. Redact the step journal and suppress automatic page state for engine failures.

## Verification

`DocumentReadTest` checks oversized replies and final results independently. `ServerScriptDispatchTest.oversizedReplyReportsTheStepWithoutRepeatingOrQuotingIt` exercises the service response, including step attribution, one evaluation and absence of the argument marker.
