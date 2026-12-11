---
name: script-screenshot-reused-task-directory
description: A new ephemeral browser can inherit a task ID's existing screenshot filenames without inheriting its browser profile.
---

## Symptom

A named locator screenshot failed with `Cannot create task artifact` even on a newly started ephemeral task. A successful capture elsewhere reported a path relative to the server's working directory.

## Cause

Ephemeral isolates the browser profile, not the evidence directory. The old writer already created `data/<id>` but opened each named file with `CREATE_NEW` and hid the I/O reason. A reused ID can therefore collide with an earlier run's file.

## Fix

Create task-local directories on demand. On a filename collision, keep the previous artifact and give the new capture a unique name. Use the receipt's actual path, size and digest; use `--download-dir` for client-side evidence rather than inferring the server's working directory.

## Verification

The script package regression test writes two different byte sequences with one requested name, checks both files, creates nested directories and rejects paths through a link. The Go HTTP test downloads an artifact absent from the script's return value, verifies its contents and rejects an existing destination or mismatched digest.
