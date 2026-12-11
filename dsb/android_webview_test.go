package main

import (
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestAttachTargetsAndroidArgValidation(t *testing.T) {
	invalid := [][]string{
		{"attach"},
		{"targets"},
		{"attach", "--adb", "7c326b3e"},
		{"attach", "--package", "com.example.app"},
		{"targets", "--adb", "7c326b3e"},
		{"targets", "--package", "com.example.app"},
		{"attach", "--endpoint", "http://127.0.0.1:9222", "--adb", "7c326b3e", "--package", "com.example.app"},
		{"targets", "--endpoint", "http://127.0.0.1:9222", "--adb", "7c326b3e"},
	}
	for _, argv := range invalid {
		if _, err := parseArgs(argv); err == nil {
			t.Fatalf("expected error for %v, got nil", argv)
		}
	}

	valid := [][]string{
		{"attach", "--adb", "7c326b3e", "--package", "com.example.app"},
		{"attach", "--adb", "7c326b3e", "--package", "com.example.app", "--url", "http://tauri.localhost/"},
		{"targets", "--adb", "7c326b3e", "--package", "com.example.app"},
	}
	for _, argv := range valid {
		args, err := parseArgs(argv)
		if err != nil {
			t.Fatalf("expected valid args for %v, got %v", argv, err)
		}
		if args.AdbSerial == nil || *args.AdbSerial != "7c326b3e" {
			t.Fatalf("unexpected AdbSerial for %v: %v", argv, args.AdbSerial)
		}
		if args.AndroidPackage == nil || *args.AndroidPackage != "com.example.app" {
			t.Fatalf("unexpected AndroidPackage for %v: %v", argv, args.AndroidPackage)
		}
	}
}

// installFakeAdb puts a fake adb script in a temp dir prepended to PATH and returns the log file path.
func installFakeAdb(t *testing.T, env map[string]string) string {
	t.Helper()
	dir := t.TempDir()
	logPath := filepath.Join(dir, "adb.log")

	if runtime.GOOS == "windows" {
		script := `@echo off
echo %*>> "%FAKE_ADB_LOG%"
echo %* | findstr /C:"shell pidof" >nul
if not errorlevel 1 goto do_pidof
echo %* | findstr /C:"shell ps -A" >nul
if not errorlevel 1 goto do_ps
echo %* | findstr /C:"cat /proc/net/unix" >nul
if not errorlevel 1 goto do_unix
echo %* | findstr /C:"forward --remove" >nul
if not errorlevel 1 exit /b 0
echo %* | findstr /C:"forward tcp:" >nul
if not errorlevel 1 goto do_forward
exit /b 0

:do_pidof
if not "%FAKE_ADB_PIDOF_FAIL%"=="" (
  echo %FAKE_ADB_PIDOF_FAIL%
  exit /b 1
)
if not "%FAKE_ADB_PIDOF%"=="" echo %FAKE_ADB_PIDOF%
exit /b 0

:do_ps
if not "%FAKE_ADB_PS%"=="" echo %FAKE_ADB_PS%
exit /b 0

:do_unix
if not "%FAKE_ADB_UNIX%"=="" echo %FAKE_ADB_UNIX%
exit /b 0

:do_forward
if not "%FAKE_ADB_FORWARD_FAIL%"=="" (
  echo %FAKE_ADB_FORWARD_FAIL%
  exit /b 1
)
exit /b 0
`
		if err := os.WriteFile(filepath.Join(dir, "adb.cmd"), []byte(script), 0o755); err != nil {
			t.Fatal(err)
		}
	} else {
		script := `#!/bin/sh
echo "$*" >> "$FAKE_ADB_LOG"
case "$*" in
  *"shell pidof"*)
    if [ -n "$FAKE_ADB_PIDOF_FAIL" ]; then echo "$FAKE_ADB_PIDOF_FAIL"; exit 1; fi
    if [ -n "$FAKE_ADB_PIDOF" ]; then echo "$FAKE_ADB_PIDOF"; fi
    exit 0
    ;;
  *"shell ps -A"*)
    if [ -n "$FAKE_ADB_PS" ]; then printf '%s\n' "$FAKE_ADB_PS"; fi
    exit 0
    ;;
  *"cat /proc/net/unix"*)
    if [ -n "$FAKE_ADB_UNIX" ]; then printf '%s\n' "$FAKE_ADB_UNIX"; fi
    exit 0
    ;;
  *"forward --remove"*)
    exit 0
    ;;
  *"forward tcp:"*)
    if [ -n "$FAKE_ADB_FORWARD_FAIL" ]; then echo "$FAKE_ADB_FORWARD_FAIL"; exit 1; fi
    exit 0
    ;;
esac
exit 0
`
		if err := os.WriteFile(filepath.Join(dir, "adb"), []byte(script), 0o755); err != nil {
			t.Fatal(err)
		}
	}

	t.Setenv("PATH", dir+string(os.PathListSeparator)+os.Getenv("PATH"))
	t.Setenv("FAKE_ADB_LOG", logPath)
	for _, k := range []string{"FAKE_ADB_PIDOF", "FAKE_ADB_PIDOF_FAIL", "FAKE_ADB_PS", "FAKE_ADB_UNIX", "FAKE_ADB_FORWARD_FAIL"} {
		t.Setenv(k, env[k])
	}
	return logPath
}

func startFakeCdpServer(t *testing.T, handler http.HandlerFunc) (*httptest.Server, int) {
	t.Helper()
	srv := httptest.NewServer(handler)
	t.Cleanup(srv.Close)
	port := srv.Listener.Addr().(*net.TCPAddr).Port
	origPick := pickFreeLocalPortFn
	pickFreeLocalPortFn = func() (int, error) { return port, nil }
	t.Cleanup(func() { pickFreeLocalPortFn = origPick })
	return srv, port
}

func TestPrepareWebViewEndpointHappyPathAndCleanupOnce(t *testing.T) {
	_, port := startFakeCdpServer(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/json/version":
			fmt.Fprintf(w, `{"Browser":"Chrome/158.0.0.0","webSocketDebuggerUrl":"ws://127.0.0.1:%d/devtools/browser"}`, r.Context().Value(http.LocalAddrContextKey).(*net.TCPAddr).Port)
		default:
			http.NotFound(w, r)
		}
	})

	logPath := installFakeAdb(t, map[string]string{
		"FAKE_ADB_PIDOF": "18306",
		"FAKE_ADB_UNIX":  "0000000000000000: 00000002 00000000 00010000 0001 01 12345 @webview_devtools_remote_18306",
	})

	endpoint, rec, cleanup, err := prepareWebViewEndpoint("7c326b3e", "com.miwang.app.bug001qa")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	wantWS := fmt.Sprintf("ws://127.0.0.1:%d/devtools/browser", port)
	if endpoint != wantWS {
		t.Fatalf("endpoint=%q want=%q", endpoint, wantWS)
	}
	if rec.Port != port || rec.Serial != "7c326b3e" || rec.Socket != "webview_devtools_remote_18306" {
		t.Fatalf("unexpected forward record: %+v", rec)
	}

	// Call cleanup twice and verify `adb forward --remove` is invoked only once.
	cleanup()
	cleanup()

	rawLog, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatal(err)
	}
	logText := string(rawLog)
	if !strings.Contains(logText, fmt.Sprintf("forward tcp:%d localabstract:webview_devtools_remote_18306", port)) {
		t.Fatalf("expected adb forward in log, got:\n%s", logText)
	}
	removeCount := strings.Count(logText, fmt.Sprintf("forward --remove tcp:%d", port))
	if removeCount != 1 {
		t.Fatalf("expected cleanup to run exactly once, got %d in:\n%s", removeCount, logText)
	}
}

func TestPrepareWebViewEndpointPSFallbackAndListFallback(t *testing.T) {
	var port int
	_, port = startFakeCdpServer(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/json/version":
			http.NotFound(w, r)
		case "/json/list":
			fmt.Fprintf(w, `[{"type":"page","webSocketDebuggerUrl":"ws://127.0.0.1:%d/devtools/page/ABC"}]`, port)
		default:
			http.NotFound(w, r)
		}
	})

	installFakeAdb(t, map[string]string{
		"FAKE_ADB_PIDOF": "",
		"FAKE_ADB_PS":    "u0_a123 9988 100 1234 5678 0 0 S com.miwang.app.bug001qa",
		"FAKE_ADB_UNIX":  "0000000000000000: 00000002 00000000 00010000 0001 01 12345 @webview_devtools_remote_9988",
	})

	endpoint, _, cleanup, err := prepareWebViewEndpoint("7c326b3e", "com.miwang.app.bug001qa")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	defer cleanup()
	want := fmt.Sprintf("ws://127.0.0.1:%d/devtools/page/ABC", port)
	if endpoint != want {
		t.Fatalf("endpoint=%q want=%q", endpoint, want)
	}
}

func TestPrepareWebViewEndpointFailureBranches(t *testing.T) {
	origTimeout := androidCdpPollTimeout
	origInterval := androidCdpPollInterval
	androidCdpPollTimeout = 150 * time.Millisecond
	androidCdpPollInterval = 30 * time.Millisecond
	t.Cleanup(func() {
		androidCdpPollTimeout = origTimeout
		androidCdpPollInterval = origInterval
	})

	cases := []struct {
		name     string
		env      map[string]string
		wantCode string
		cdp404   bool
	}{
		{
			name:     "process_not_found",
			env:      map[string]string{},
			wantCode: ErrCodeAndroidWebViewNotFound,
		},
		{
			name: "debug_off",
			env: map[string]string{
				"FAKE_ADB_PIDOF": "18306",
				"FAKE_ADB_UNIX":  "0000000000000000: 00000002 00000000 00010000 0001 01 12345 @stetho_other",
			},
			wantCode: ErrCodeAndroidWebViewDebugOff,
		},
		{
			name: "forward_failed",
			env: map[string]string{
				"FAKE_ADB_PIDOF":        "18306",
				"FAKE_ADB_UNIX":         "@webview_devtools_remote_18306",
				"FAKE_ADB_FORWARD_FAIL": "error: cannot bind listener",
			},
			wantCode: ErrCodeAdbForwardFailed,
		},
		{
			name: "device_unavailable",
			env: map[string]string{
				"FAKE_ADB_PIDOF_FAIL": "error: device '7c326b3e' not found",
			},
			wantCode: ErrCodeAdbUnavailable,
		},
		{
			name: "cdp_discovery_failed",
			env: map[string]string{
				"FAKE_ADB_PIDOF": "18306",
				"FAKE_ADB_UNIX":  "@webview_devtools_remote_18306",
			},
			wantCode: ErrCodeCdpDiscoveryFailed,
			cdp404:   true,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if tc.cdp404 {
				startFakeCdpServer(t, func(w http.ResponseWriter, r *http.Request) {
					http.NotFound(w, r)
				})
			}
			installFakeAdb(t, tc.env)
			_, _, _, err := prepareWebViewEndpoint("7c326b3e", "com.miwang.app.bug001qa")
			if err == nil {
				t.Fatalf("expected error %s, got nil", tc.wantCode)
			}
			var awErr *androidWebViewError
			if !errors.As(err, &awErr) || awErr.Code != tc.wantCode {
				t.Fatalf("got err=%v want code=%s", err, tc.wantCode)
			}
			resp := androidWebViewFailureResponse(err)
			if resp.Ok() {
				t.Fatalf("expected ok=false")
			}
			if got := objStr(resp.Data(), "errorCode"); got != tc.wantCode {
				t.Fatalf("errorCode=%q want=%q", got, tc.wantCode)
			}
			if got := objStr(resp.Data(), "actionStatus"); got != "not-started" {
				t.Fatalf("actionStatus=%q want=not-started", got)
			}
		})
	}
}

func TestAttachAndCloseAndroidForwardLifecycle(t *testing.T) {
	forwardsPath := filepath.Join(t.TempDir(), "android-forwards.json")
	t.Setenv("DSB_ANDROID_FORWARDS_PATH", forwardsPath)

	var port int
	_, port = startFakeCdpServer(t, func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, `{"webSocketDebuggerUrl":"ws://127.0.0.1:%d/devtools/browser"}`, port)
	})
	logPath := installFakeAdb(t, map[string]string{
		"FAKE_ADB_PIDOF": "18306",
		"FAKE_ADB_UNIX":  "@webview_devtools_remote_18306",
	})

	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		request, err := DecodeJSON(string(body)); if err != nil { t.Error(err); return }
		if objStr(request,"method") == "close" {
			io.WriteString(w, `{"ok":true,"code":1,"data":{"mode":"external-cdp","hostRetained":true}}`)
			return
		}
		if objStr(request,"method") != "run_script" || !strings.Contains(objStr(objGet(request,"params"),"code"), "browserUse.attach") { t.Errorf("unexpected start request: %s",body) }
		io.WriteString(w, `{"ok":true,"data":{"result":{"ok":true}}}`)
	}))
	defer server.Close()

	// 1. attach saves forward mapping
	args, err := parseArgs([]string{"--id", "2001", "--base-url", server.URL, "--no-auto-start", "--no-record", "start", "--adb", "7c326b3e", "--package", "com.miwang.app.bug001qa"})
	if err != nil {
		t.Fatal(err)
	}
	client, err := buildClient(args)
	if err != nil {
		t.Fatal(err)
	}
	printer := NewPrinter(args)
	printer.Out, printer.ErrOut = &strings.Builder{}, &strings.Builder{}
	code, err := dispatch(client, args, printer)
	if err != nil || code != ExitOK {
		t.Fatalf("attach failed: code=%d err=%v out=%s", code, err, printer.Out.(*strings.Builder).String())
	}

	records, _ := loadAndroidForwards()
	if rec, ok := records["2001"]; !ok || rec.Port != port {
		t.Fatalf("expected saved forward for task 2001 on port %d, got %+v", port, records)
	}

	// 2. close removes forward and clears mapping
	closeArgs, err := parseArgs([]string{"--id", "2001", "--base-url", server.URL, "--no-auto-start", "--no-record", "close"})
	if err != nil {
		t.Fatal(err)
	}
	closeClient, err := buildClient(closeArgs)
	if err != nil {
		t.Fatal(err)
	}
	closePrinter := NewPrinter(closeArgs)
	closePrinter.Out, closePrinter.ErrOut = &strings.Builder{}, &strings.Builder{}
	code, err = dispatch(closeClient, closeArgs, closePrinter)
	if err != nil || code != ExitOK {
		t.Fatalf("close failed: code=%d err=%v", code, err)
	}

	records, _ = loadAndroidForwards()
	if len(records) != 0 {
		t.Fatalf("expected forwards map empty after close, got %+v", records)
	}
	rawLog, _ := os.ReadFile(logPath)
	if !strings.Contains(string(rawLog), fmt.Sprintf("forward --remove tcp:%d", port)) {
		t.Fatalf("expected adb forward --remove after close, got:\n%s", string(rawLog))
	}
}
