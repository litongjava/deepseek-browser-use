package main

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestAndroidReplaceRequiresSelection(t *testing.T) {
	for _, flags := range [][]string{{"--replace"}, {"--replace", "--target-id= "}, {"--replace", "--url="}, {"--replace", "--list-targets", "--target-id=a"}} {
		if _, err := parseArgs(append([]string{"start", "--adb", "device", "--package", "app"}, flags...)); err == nil {
			t.Fatalf("accepted %v", flags)
		}
	}
	for _, argv := range [][]string{{"start", "--url=private"}, {"-e", "return 1", "--url=private"}, {"--url=private"}} {
		if _, err := parseArgs(argv); err == nil || !strings.Contains(err.Error(), "page.goto") || strings.Contains(err.Error(), "private") {
			t.Fatalf("navigation hint: %v", err)
		}
	}
}

func TestAndroidAmbiguousDiscovery(t *testing.T) {
	installFakeAdb(t, map[string]string{"FAKE_ADB_UNIX": "@webview_devtools_remote_123 @webview_devtools_remote_124"})
	if got, err := findWebViewDevToolsSocket("device", []string{"12"}); got != "" || err != nil {
		t.Fatalf("PID prefix matched: %q %v", got, err)
	}
	if _, err := findWebViewDevToolsSocket("device", []string{"123", "124"}); err == nil {
		t.Fatal("selected arbitrary socket")
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, `[{"type":"page","webSocketDebuggerUrl":"ws://a"},{"type":"page","webSocketDebuggerUrl":"ws://b"}]`)
	}))
	defer server.Close()
	if _, err := probeCdpList(server.Client(), server.URL); err == nil {
		t.Fatal("selected arbitrary page")
	}
}

func TestAndroidReplaceForwardOwnership(t *testing.T) {
	for _, result := range []string{"success", "refused", "unknown"} {
		t.Run(result, func(t *testing.T) {
			t.Setenv("DSB_ANDROID_FORWARDS_PATH", filepath.Join(t.TempDir(), "forwards.json"))
			log := installFakeAdb(t, map[string]string{"FAKE_ADB_PIDOF": "123", "FAKE_ADB_UNIX": "@webview_devtools_remote_123"})
			_, port := startFakeCdpServer(t, func(w http.ResponseWriter, r *http.Request) {
				fmt.Fprintf(w, `{"webSocketDebuggerUrl":"ws://%s/devtools/browser"}`, r.Host)
			})
			saveAndroidForward(2001, androidForwardRecord{Serial: "old", Port: 1111})
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				body, _ := io.ReadAll(r.Body)
				request, _ := DecodeJSON(string(body))
				args := objGet(objGet(request, "params"), "args")
				if objGet(args, "replace") != true || objStr(args, "targetId") != "confirmed" {
					t.Error("missing selection or replacement flag")
				}
				switch result {
				case "success":
					io.WriteString(w, `{"ok":true,"data":{"result":{"ok":true,"data":{"replaced":true}}}}`)
				case "refused":
					io.WriteString(w, `{"ok":false,"msg":"EXTERNAL_TARGET_NOT_FOUND"}`)
				case "unknown":
					io.WriteString(w, `{"ok":true,"data":{}}`)
				}
			}))
			defer server.Close()
			args, err := parseArgs([]string{"--id", "2001", "--base-url", server.URL, "--no-record", "start", "--adb", "device", "--package", "app", "--target-id", "confirmed", "--replace"})
			if err != nil {
				t.Fatal(err)
			}
			client, err := buildClient(args)
			if err != nil {
				t.Fatal(err)
			}
			out := NewPrinter(args)
			out.Out, out.ErrOut = io.Discard, io.Discard
			code, err := dispatch(client, args, out)
			records, _ := loadAndroidForwards()
			calls, _ := os.ReadFile(log)
			removed := func(p int) bool { return strings.Contains(string(calls), fmt.Sprintf("--remove tcp:%d", p)) }
			success := result == "success"
			if (err == nil && code == ExitOK) != success || removed(1111) != success || removed(port) != (result == "refused") || (records["2001"].Port == port) != success || (!success && records["2001"].Port != 1111) {
				t.Fatalf("code=%d err=%v records=%v adb=%s", code, err, records, calls)
			}
		})
	}
}
