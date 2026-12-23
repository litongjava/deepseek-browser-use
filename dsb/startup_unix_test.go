//go:build !windows

package main

import (
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestJavaSelectionAndStartupFailure(t *testing.T) {
	root := t.TempDir()
	install := func(name, version string) string {
		bin := filepath.Join(root, name, "bin")
		if err := os.MkdirAll(bin, 0700); err != nil {
			t.Fatal(err)
		}
		script := "#!/bin/sh\nif [ \"$1\" = -version ]; then echo 'openjdk version \"" + version + "\"' >&2; exit 0; fi\necho 'Invalid or corrupt jarfile token=private' >&2; exit 1\n"
		if err := os.WriteFile(filepath.Join(bin, "java"), []byte(script), 0700); err != nil {
			t.Fatal(err)
		}
		return bin
	}
	t.Setenv("JAVA_HOME", filepath.Dir(install("old", "1.8.0")))
	bin := install("new", "21.0.6")
	t.Setenv("PATH", bin)
	if got, err := findJava(); err != nil || got != filepath.Join(bin, "java") {
		t.Fatalf("java: %s %v", got, err)
	}
	jar := filepath.Join(root, "bad.jar")
	log := (ServerLayout{RepoDir: root, Port: 0}).errLog()
	if err := os.MkdirAll(filepath.Dir(log), 0700); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{jar, log} {
		if err := os.WriteFile(path, []byte("UnsupportedClassVersionError\n"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	start := time.Now()
	_, err := startBackend(root, 0, "", jar, 10, &Printer{Out: io.Discard, ErrOut: io.Discard})
	if err == nil || time.Since(start) >= 8*time.Second || !strings.Contains(err.Error(), "Invalid or corrupt jarfile") || strings.Contains(err.Error(), "private") {
		t.Fatalf("startup: %v after %s", err, time.Since(start))
	}
}
