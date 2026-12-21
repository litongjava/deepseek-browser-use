---
name: external-cdp-script-cleanup
description: An external CDP replacement succeeds but the script returns HTTP 500 when the old page had a script route.
---

## Symptom

After `page.route()` and `browserUse.attach({endpoint, replace:true})` in one script, the client received HTTP 500. A new script was already on the destination page.

## Cause

The old CDP connection was disconnected before `ScriptSession` finished. Its final cleanup called `page.unroute()` on the disconnected page, masking the successful replacement with a target-closed error.

## Fix

Register script listener cleanup with the external page's detach handlers. Whichever happens first, script exit or detach, removes and runs the cleanup exactly once. Do not replay the switch on an uncertain response; inspect the binding in a new script.

## Verification

`AttachReplaceTest.scriptRoutesAreRemovedOnceBeforeDisconnect` checks normal exit, replacement and old-handle rejection. On an isolated visible Chromium, switching between two marked tabs with a route and console listener returned `replaced:true` and retained both tabs. Switching from Chromium with a script route to an Android WebView and back with a console listener also preserved both hosts.
