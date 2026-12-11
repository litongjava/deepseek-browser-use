---
name: server-script-packaged-loopback
description: A healthy release server rejects local commands and listens on all interfaces when home configuration masks the packaged address.
---

## Symptom

After a release restart health succeeded, but a local CLI command received HTTP 403 and the socket was bound to `*:10049` rather than loopback.

## Cause

With the shipped framework and a home `.env` containing no listener settings, `EnvUtils.load(args)` logged a read of the packaged `app.properties`, yet `EnvUtils.get("server.address")` returned null. The same jar returned `127.0.0.1` with an empty home. The framework used its wildcard fallback; the command interceptor correctly refused unauthenticated requests.

## Fix

Load configuration with the actual arguments and supply missing listener defaults in the application entry point, before the framework opens the socket. Preserve explicit operator settings. Do not weaken the token check, trust the Host header, or modify the user's home configuration.

## Verification

Two fresh-JVM regression tests check a home `.env` and an explicit listener override. Using the production launcher and a private working directory without extra classpath resources, `ss` showed the Java PID on IPv4 loopback port 27139. An ephemeral headless task clicked and read a counter, then closed with zero remaining tasks.
