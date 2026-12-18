package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestServerDisplayFillsOnlyAMissingDisplay(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	env := map[string]string{}
	getenv := func(name string) string { return env[name] }
	if got := serverDisplay("linux", getenv); got != "" {
		t.Fatalf("no config: %q", got)
	}
	if err := os.MkdirAll(filepath.Join(home, ".dsb"), 0o755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(home, ".dsb", "config.json")
	if err := os.WriteFile(path, []byte(`{"repoDir":"/r","display":":1"}`), 0o644); err != nil {
		t.Fatal(err)
	}
	if got := serverDisplay("linux", getenv); got != ":1" {
		t.Fatalf("configured: %q", got)
	}
	if got := serverDisplay("windows", getenv); got != "" {
		t.Fatalf("windows: %q", got)
	}
	for _, name := range []string{"DISPLAY", "WAYLAND_DISPLAY"} {
		env = map[string]string{name: ":0"}
		if got := serverDisplay("linux", getenv); got != "" {
			t.Fatalf("%s set: %q", name, got)
		}
	}
}
