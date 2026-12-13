---
name: dsb-global-option-help
description: A single global option before --help or -h was mistaken for a help topic.
---

## Symptom

`dsb --no-auto-start --help` and `dsb --timeout=5 -h` returned a usage error, although `dsb --timeout 5 -h` printed root help.

## Cause

The two-argument shortcut treated the first token as a command before normal parsing could recognize global options.

## Fix

Use the common option index and option conversion to recognize a complete global option. Keep missing values and unknown topics on the usage path, before client creation.

## Verification

`TestGlobalOptionHelp` and `TestHelpRouting` compare output streams and exit codes. An isolated executable check also verified no network activity or output files for `-e --help` and `--out --help`.
