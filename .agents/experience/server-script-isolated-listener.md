---
name: server-script-isolated-listener
description: Verify that a test JVM, not the shared backend, owns a private listener before a live browser comparison.
---

## Symptom

A private launch did not answer on its requested port. Its log showed an attempted bind to the occupied default port. A later socket-owner comparison using a shell background-job PID could not establish ownership either.

## Cause

Passing a port property alone did not establish which configuration the JVM loaded. With a shell wrapping the JVM, a job identifier or wrapper PID is not sufficient proof of which process opened the socket.

## Fix

Put the private `app.properties` first on the runtime classpath; give the JVM a separate working directory and user home. Launch Java directly as a subprocess and compare its PID with the listening socket owner. Set the private `DSB_BASE_URL` explicitly. Abort before invoking any browser actions if the comparison fails. Give headed start an explicit verified X display, and terminate only the owned process group on exit.

## Verification

With the packaged server on its owned loopback listener on port 27139, the headless local counter returned `1` via both the server script and the three individual commands. The test process exited, and a separate socket inspection found no listener left on that port. This verified the isolated launch, not deployment on the shared service.
