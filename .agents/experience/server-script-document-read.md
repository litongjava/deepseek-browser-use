---
name: server-script-document-read
description: A missing locator keeps waiting after a reload or a target frame detaches.
---

## Symptom

A bounding box requested on the old document consumes its timeout or resolves against the next document.

## Cause

Locators resolve lazily across navigation. Comparing URLs misses a reload and wrongly rejects hash changes.

## Fix

For fixed locator reads only, retain the target document handle, wait for attachment in bounded slices, and check document identity before and after the single read. Leave actions, assertions and explicit waits alone.

## Verification

`DocumentReadTest` checks the stale path without dispatch. On a private headed dsb task, a same-URL reload and removal of a targeted iframe after 350 ms ended 6000 ms bounding-box waits with PAGE_CHANGED in 631 and 656 ms. A locator wait crossed a reload and a text read survived a hash change.
