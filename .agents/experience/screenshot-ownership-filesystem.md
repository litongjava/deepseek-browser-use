---
name: screenshot-ownership-filesystem
description: TemporaryScreenshotsTest previews zero eligible screenshots on filesystems without user xattrs.
---

## Symptom
On this Linux host the default JVM temporary directory yielded zero cleanup candidates instead of one.

## Cause
The temporary mount rejected user attributes. A recognized filename alone is not evidence of ownership.

## Fix
Verify the written marker and secure deletion support before reporting management. Probe capability independently in tests and exercise both the JVM temporary and Maven build directories. Preserve unmarked files.

## Verification
On JDK 21 with tmpfs and ext4, `mvn -o -B -ntp -pl playwright-server -Dgpg.skip -Dtest=TemporaryScreenshotsTest test` passed all five tests without skips or temporary-directory overrides.
