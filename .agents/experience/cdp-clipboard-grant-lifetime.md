---
name: cdp-clipboard-grant-lifetime
description: A CDP-launched Chrome task reports successful permission setup but its first clipboard read is denied.
---

## Symptom

On a loopback fixture, `navigator.clipboard.writeText()` followed by `readText()` failed with `NotAllowedError: Read permission denied` before an explicit origin grant. Chrome had already accepted the startup permission command.

## Cause

The startup code granted permissions on a separate diagnostic CDP connection, then closed that connection. Its acknowledgement did not demonstrate that the task's live context retained the grant.

## Fix

Grant the web permission names through the long-lived Playwright `BrowserContext` that owns the task pages. Keep download setup and version discovery on their existing diagnostic connection.

## Verification

On an isolated packaged server, headless Chrome in CDP mode returned the exact clipboard marker from a secure loopback page before any explicit origin grant. The same script correlated its routed HTTP 201 response with the task recorder by request ID.
