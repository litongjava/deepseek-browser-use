package main

import (
	"errors"
	"io"
	"runtime/debug"
	"strings"
	"testing"
	"time"
)

func TestTextParamsStayLiteral(t *testing.T) {
	parsed, err := parseKV([]string{"text=2026", "selector=007", "index=3", "exact=true"})
	if err != nil {
		t.Fatal(err)
	}
	if value, _ := parsed.Get("text"); value != "2026" {
		t.Fatalf("text must stay a string, got %#v", value)
	}
	if value, _ := parsed.Get("selector"); value != "007" {
		t.Fatalf("selector must stay literal, got %#v", value)
	}
	if value, _ := parsed.Get("exact"); value != true {
		t.Fatalf("other params still decode as JSON, got %#v", value)
	}
}

func TestVersionShowsCommit(t *testing.T) {
	settings := []debug.BuildSetting{{Key: "vcs.revision", Value: "8dc3b62cd256"}, {Key: "vcs.modified", Value: "true"}}
	if got := versionFromSettings(settings); got != version+" (8dc3b62c-dirty)" {
		t.Fatalf("unexpected version: %s", got)
	}
	if got := versionFromSettings(nil); got != version {
		t.Fatalf("no vcs info must fall back to the plain version: %s", got)
	}
}

func quietPrinter() *Printer {
	return &Printer{Mode: "full", Out: io.Discard, ErrOut: io.Discard}
}

func TestWaitForIdleNeedsTwoEmptyReads(t *testing.T) {
	counts := []int{1, 0, 1, 0, 0}
	reads := 0
	read := func(string) (int, []activeTask, error) {
		value := counts[reads]
		reads++
		if value == 0 {
			return 0, nil, nil
		}
		return value, []activeTask{{id: value}}, nil
	}
	code, err := waitForIdle("x", 100, "restart", quietPrinter(), read, func(time.Duration) {})
	if err != nil || code != ExitOK {
		t.Fatalf("code=%d err=%v", code, err)
	}
	if reads != len(counts) {
		t.Fatalf("one empty read during a handover must not count as idle: reads=%d", reads)
	}
}

func TestWaitForIdleGivesUpWithoutActing(t *testing.T) {
	read := func(string) (int, []activeTask, error) {
		return 2, []activeTask{{id: 1}, {id: 2}}, nil
	}
	code, err := waitForIdle("x", 4, "restart", quietPrinter(), read, func(time.Duration) {})
	if err != nil || code != ExitBusiness {
		t.Fatalf("a busy service must refuse: code=%d err=%v", code, err)
	}
}

func TestWaitForIdleStopsWhenServiceIsGone(t *testing.T) {
	read := func(string) (int, []activeTask, error) { return 0, nil, errors.New("gone") }
	code, err := waitForIdle("x", 4, "stop", quietPrinter(), read, func(time.Duration) {})
	if err != nil || code != ExitOK {
		t.Fatalf("code=%d err=%v", code, err)
	}
}

func TestRawPrintsSelectedTextVerbatim(t *testing.T) {
	var sink stringSink
	path := "data.result"
	printer := &Printer{Mode: "json", Out: &sink, ErrOut: io.Discard, Select: &path, Raw: true}
	printer.JSON(ObjOf("data", ObjOf("result", "line one\nline two")))
	if sink.text != "line one\nline two\n" {
		t.Fatalf("raw output must keep real newlines: %q", sink.text)
	}
}

func TestIsolatedDesktopWarning(t *testing.T) {
	if msg := isolatedDesktopWarningFor(""); msg != "" {
		t.Fatalf("empty desktop must not warn: %q", msg)
	}
	if msg := isolatedDesktopWarningFor("Default"); msg != "" {
		t.Fatalf("Default desktop must not warn: %q", msg)
	}
	if msg := isolatedDesktopWarningFor("default"); msg != "" {
		t.Fatalf("case-insensitive default desktop must not warn: %q", msg)
	}
	msg := isolatedDesktopWarningFor("exebox-ABC123")
	if msg == "" || !strings.Contains(msg, "exebox-ABC123") || !strings.Contains(msg, "dsb server start") {
		t.Fatalf("isolated desktop must warn with desktop name and guidance: %q", msg)
	}
}

type stringSink struct{ text string }

func (s *stringSink) Write(data []byte) (int, error) {
	s.text += string(data)
	return len(data), nil
}
