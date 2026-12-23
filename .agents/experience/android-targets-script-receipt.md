---
name: android-targets-script-receipt
description: Android start --list-targets prints only start OK, hiding candidate targets.
---

## Symptom
Successful target enumeration and attach commands show only the startup status and elapsed time.

## Cause
Android start dispatches run_script, so the command receipt lives under data.result. The startup formatter looked for browser information on the outer envelope instead.

## Fix
Render the inner receipt with the targets or attach formatter. Keep explicit projections on the original envelope, for example `--select data.result.data.targets`.

## Verification
`go test -run '^TestAndroidStartOutput$'` exercises parse, dispatch, fake ADB and local HTTP responses for listing, replacement, summary, raw JSON and selection. All seven scenarios passed without using a device.
