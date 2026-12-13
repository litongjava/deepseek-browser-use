package main

import (
	"os"
	"strings"
	"testing"
)

func TestGlobalOptionHelp(t *testing.T) {
	for _, option := range []string{"--no-auto-start", "--no-record", "--timeout=5", "-v"} {
		for _, flag := range []string{"--help", "-h"} {
			t.Run(option+"/"+flag, func(t *testing.T) {
				checkHelp(t, []string{option, flag}, helpText(""), ExitOK)
			})
		}
	}
}

func TestHelpRouting(t *testing.T) {
	for _, tc := range []struct{ args, topic string }{
		{"--help", ""}, {"-h", ""}, {"--timeout 5 --help", ""},
		{"script --help", "script"}, {"--no-auto-start script -h", "script"}, {"help script", "script"},
	} {
		t.Run(tc.args, func(t *testing.T) {
			checkHelp(t, strings.Fields(tc.args), helpText(tc.topic), ExitOK)
		})
	}
	for _, args := range []string{
		"help unknown-topic", "unknown-topic --help", "js -h", "--unknown-option --help",
		"--no-record=1 --help", "--no --help", "--timeout=bad --help", "--out= -h",
		"-e --help", "--out --help", "--timeout -h",
	} {
		t.Run(args, func(t *testing.T) {
			checkHelp(t, strings.Fields(args), "", ExitUsage)
		})
	}
}

func checkHelp(t *testing.T, argv []string, want string, code int) {
	t.Helper()
	t.Chdir(t.TempDir())
	t.Setenv("DSB_AUTO_START", "0")
	t.Setenv("DSB_BASE_URL", "://invalid")
	stdout, stderr := os.Stdout, os.Stderr
	defer func() { os.Stdout, os.Stderr = stdout, stderr }()
	file := func(name string) *os.File {
		f, err := os.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { f.Close() })
		return f
	}
	os.Stdout, os.Stderr = file("stdout"), file("stderr")
	got := run(argv)
	out, errOut := os.ReadFile("stdout")
	diagnostics, errLog := os.ReadFile("stderr")
	wantErr := ""
	if code == ExitUsage {
		wantErr = "Unknown help topic\n"
	}
	if errOut != nil || errLog != nil || got != code || string(out) != want || string(diagnostics) != wantErr {
		t.Fatalf("%v: exit=%d want=%d stdout matches=%t stderr=%q", argv, got, code, string(out) == want, diagnostics)
	}
}
