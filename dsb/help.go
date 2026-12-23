package main

import (
	"fmt"
	"strings"
)

var publicCommands = []string{"start", "close", "health", "server", "diagnose", "upload", "version", "help", "script", "last", "history", "report"}

func suggestAction(input string, choices []string) string {
	return "unknown action " + input + "; choose " + strings.Join(choices, ", ")
}

func publicCommand(name string) bool {
	for _, cmd := range publicCommands {
		if cmd == name {
			return true
		}
	}
	return false
}

func helpText(command string) string {
	if command == "" || command == "help" {
		return `dsb — browser automation

Usage: dsb [global options] <command> [options]
       dsb -e 'return await page.title()'
       dsb script <file|-> [--arg k=v] [--state]

Commands: start, close, health, server, diagnose, upload, version, help, script
Local evidence only (no browser request): last, history, report
Browser actions run inside the server. Discover bindings with:
  dsb -e 'return browserUse.help()' --raw
Navigation: dsb -e 'await page.goto(browserUse.args.url)' --arg url=https://example.org
Android: start --adb SERIAL --package PKG --list-targets, then select --target-id or exact --url (not navigation).
Page globals: dsb -e 'return await page.evaluate(() => document.title)'

Global options (before or after the command): --id ID, --base-url URL, --timeout SEC, --summary, --raw, --select EXPR,
                --out FILE, --sensitive, --no-record, --help, --version
Exit: 0 success; 1 transport/protocol; 2 server/script error; 3 usage.
`
	}
	if !publicCommand(command) { return "Unknown help topic\n" }
	if command == "script" {
		return "dsb script <file|-> | dsb script -e CODE | dsb -e CODE\n  --arg K=V, --arg-file K=FILE (repeatable), --state, --failure-screenshot, --download-dir DIR, --timeout SEC, --out FILE, --select EXPR, --raw, --summary, --sensitive\n"
	}
	var b strings.Builder
	fmt.Fprintf(&b,"dsb %s\n",command)
	for _, spec := range subcommandSpecs[command] { fmt.Fprintf(&b,"  %s %s\t%s\n",strings.Join(spec.names,", "),spec.metavar,spec.help) }
	return b.String()
}
