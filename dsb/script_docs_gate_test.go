package main

import (
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

func TestScriptCommandDocsAndHelp(t *testing.T) {
	old := regexp.MustCompile(`\bdsb(?:\.exe)?[ \t]+(?:(?:--(?:id|port|session|timeout|record-dir|base-url|host|use)[ =][^\s`+"`"+`]+|--no-(?:record|auto-start))[ \t]+)*(?:run|batch|js|state)\b`)
	check := func(path, text string) {
		t.Helper()
		for i, line := range strings.Split(text, "\n") {
			if hit := old.FindString(line); hit != "" {
				t.Errorf("%s:%d: obsolete invocation %q", path, i+1, hit)
			}
		}
	}
	for _, cmd := range append([]string{""}, publicCommands...) {
		check("help "+cmd, helpText(cmd))
	}
	for _, root := range []string{"../README.md", "README.md", "../docs", "../.agents/skills"} {
		err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
			if err != nil { return err }
			if d.IsDir() || filepath.ToSlash(path) == "../docs/cli-migration.md" { return nil }
			switch filepath.Ext(path) {
			case ".md", ".txt", ".json", ".js", ".mjs", ".sh", ".ps1", ".ts", ".yaml", ".yml":
				data, err := os.ReadFile(path)
				if err != nil { return err }
				check(path, string(data))
			}
			return nil
		})
		if err != nil { t.Fatal(err) }
	}
}
