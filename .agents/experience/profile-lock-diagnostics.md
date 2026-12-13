---
name: profile-lock-diagnostics
description: Linux profile lock hints stay unknown for both present and exited local PIDs when a procfs numeric value is read with Files.readString.
---

## Symptom

With three synthetic Chromium singleton links and a matching hostname, both a present PID and an exited child PID produced the unknown hint instead of distinct possible-use and possibly-stale hints.

## Cause

On the tested Linux/JDK 21 combination, `/proc/sys/kernel/pid_max` reported size zero. `Files.readString` returned only its first digit, which parsed successfully as a much smaller PID limit. Reading the hostname the same way worked, masking the problem.

## Fix

Read the two fixed kernel values with a bounded `readNBytes` and require a complete newline-terminated value. Check only the matching PID directory, without following the profile links. Missing or ambiguous evidence never authorizes opening the profile.

## Verification

In a private PID and UTS namespace, `Files.readString` returned one byte for `pid_max` versus eight with `readNBytes(66)`. `BrowserProfileLockTest` passed all eight tests. A packaged-jar probe distinguished a visible local PID, an exited child and a lone dangling link without changing the synthetic files or connecting to the test listener.
