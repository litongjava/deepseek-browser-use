---
name: temporary-screenshot-ownership
description: A screenshot name or task ID cannot distinguish expired previews from existing evidence or user deliverables.
---

## Symptom
Generated script previews accumulated while filename-based retention could target unrelated evidence from reused task directories.

## Cause
The legacy retention pattern missed script UUIDs and did not prove who created a file. A script-returned path also need not be a captured screenshot.

## Fix
Only mark newly created temporary screenshots. Verify the file identity, digest and single link before expiry, skip active tasks and use the dedicated screenshots scope. Build optional attachments from capture bytes rather than reading guest-selected paths.

## Verification
TemporaryScreenshotsTest uses isolated files and proxy pages to exercise changed, replaced, hard-linked and symbolic-link files, dry runs, sensitive rejection, explicit deliveries and bounded attachments. ScriptUsageTest and ScreenshotPathTest cover collisions and linked parents.
