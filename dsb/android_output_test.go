package main

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestAndroidStartOutput(t *testing.T) {
	t.Setenv("DSB_ANDROID_FORWARDS_PATH", filepath.Join(t.TempDir(), "forwards.json"))
	installFakeAdb(t, map[string]string{"FAKE_ADB_PIDOF": "123", "FAKE_ADB_UNIX": "@webview_devtools_remote_123"})
	startFakeCdpServer(t, func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, `{"webSocketDebuggerUrl":"ws://%s/devtools/browser"}`, r.Host)
	})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		request, _ := DecodeJSON(string(body))
		params := objGet(request, "params")
		if objStr(request, "method") != "run_script" {
			t.Error("expected run_script")
		}
		switch objStr(params, "code") {
		case "return await browserUse.targets(browserUse.args)":
			io.WriteString(w, `{"ok":true,"data":{"result":{"ok":true,"data":{"targets":[{"targetId":"one","title":"First","url":"https://example.org/1"},{"targetId":"two","title":"Second","url":"https://example.org/2"}]}}}}`)
		case "return await browserUse.attach(browserUse.args)":
			args := objGet(params, "args")
			if objGet(args, "replace") != true || objStr(args, "targetId") != "two" {
				t.Error("missing replacement selection")
			}
			io.WriteString(w, `{"ok":true,"data":{"result":{"ok":true,"data":{"id":42,"replaced":true,"browser":{"targetId":"two","page":{"title":"Second","currentUrl":"https://example.org/2"}}}}}}`)
		default:
			t.Error("unexpected script")
		}
	}))
	defer server.Close()
	for _, tc := range []struct {
		name, flags string
		want        []string
	}{
		{"list", "--list-targets", []string{"targets OK", "count=2", "one", "First", "two", "Second", "https://example.org/2"}},
		{"summary", "--list-targets --summary", []string{"count=2", "First|https://example.org/1|one", "Second|https://example.org/2|two"}},
		{"raw", "--list-targets --raw", []string{`"targets"`, `"two"`}},
		{"select", "--list-targets --select data.result.data.targets.1.targetId --raw", []string{"two"}},
		{"attach", "--target-id two --replace", []string{"attach OK", "replaced=true", "target=two", "Second"}},
		{"attach-summary", "--target-id two --replace --summary", []string{"replaced=true", "target=two"}},
		{"attach-raw", "--target-id two --replace --raw", []string{`"replaced"`, `"targetId"`, `"two"`}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			argv := []string{"--id", "42", "--base-url", server.URL, "--no-record", "start", "--adb", "device", "--package", "app"}
			args, err := parseArgs(append(argv, strings.Fields(tc.flags)...))
			if err != nil {
				t.Fatal(err)
			}
			client, err := buildClient(args)
			if err != nil {
				t.Fatal(err)
			}
			var buf strings.Builder
			out := NewPrinter(args)
			out.Out, out.ErrOut = &buf, io.Discard
			code, err := dispatch(client, args, out)
			if err != nil || code != ExitOK || out.SelectMissed {
				t.Fatalf("dispatch: %d %v", code, err)
			}
			got := strings.TrimSpace(buf.String())
			for _, want := range tc.want {
				if !strings.Contains(got, want) {
					t.Fatalf("missing %q in %q", want, got)
				}
			}
			if args.Compact && strings.Contains(got, "\n") || args.Select != nil && got != "two" {
				t.Fatalf("unexpected output: %q", got)
			}
			if args.Raw && args.Select == nil {
				value, err := DecodeJSON(got)
				if err != nil || objGet(value, "ok") != true || objGet(objGet(value, "data"), "result") != nil {
					t.Fatalf("expected unwrapped receipt: %q", got)
				}
			}
		})
	}
}
