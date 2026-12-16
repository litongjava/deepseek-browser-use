---
name: linux-chrome-atspi-session
description: Headed Chrome started by dsb has a working DOM and X11 window but no controls in a session AT-SPI client.
---

## Symptom

CDP works but the native client cannot find the browser PID on its accessibility bus.

## Cause

Local Chrome launches through ChromeLauncher, not the Playwright persistent-context path. DISPLAY selects the X server, not the accessibility bus. The X root property can point to a different registry, and forcing renderer accessibility alone does not guarantee registration.

## Fix

For a new local X11 Chrome, omit `accessibility` to try AT-SPI by default. Resolve the current user's session `org.a11y.Bus.GetAddress`, set the AT-SPI address only for the Chrome child and verify its PID among registered applications. On failure, report `accessibility:false` with `accessibilityNote` without losing a functioning browser. Use `--display :N --accessibility` or `accessibility:true` with an explicit display to require registration. Use `accessibility:false` to opt out. Omission on reuse preserves the launch configuration; explicit conflicts fail. Do not change desktop settings.

## Verification

In a private X11 and D-Bus session with desktop accessibility active, use a fresh ephemeral Chrome, verify `browserUse.help('start')` and the start receipt, then match the launched PID and X11 window in a native client. Invoke the unique test button's AT-SPI press once and verify the DOM counter changed from 0 to 1 through dsb. With the registry inactive, a functioning CDP endpoint must not be reported as successful accessibility registration.

The default-on candidate passed this check without `--accessibility` (222 nodes, one press). Explicit opt-out survived reuse. With a missing session bus or an unregistered Chrome, ordinary startup retained a working DOM and reported the reason; required mode rejected both cases. Chrome may rewrite `/proc/<pid>/cmdline` into one space-separated field. For the isolated fixture, normalize NULs and split on whitespace before checking the exact flags.
