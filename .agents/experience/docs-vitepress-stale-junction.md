---
name: VitePress missing after moving the docs checkout
description: Diagnose a stale Windows pnpm junction when docs:build cannot load vitepress.js.
---

## Symptom

In the sibling docs repository, `pnpm docs:build` fails with `MODULE_NOT_FOUND` for `node_modules/vitepress/bin/vitepress.js` even though `node_modules` exists.

## Cause

`fs.readlinkSync('node_modules/vitepress')` showed an absolute junction into the previous checkout, and `fs.existsSync('node_modules/vitepress')` returned false. A non-interactive `pnpm install --frozen-lockfile` then refused to purge the existing modules directory.

## Fix

Move the docs checkout's `node_modules` to a fresh backup directory. From the docs checkout, run `pnpm install --frozen-lockfile` to create links at the current location without changing the lockfile.

## Verification

`pnpm docs:build` completed with VitePress 1.6.4, `docs/.vitepress/dist/index.html` was nonempty, and the docs working tree remained clean.
