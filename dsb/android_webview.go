package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Android WebView discovery error codes. All represent pre-dispatch refusals
// (actionStatus: "not-started", retrySafe: true).
const (
	ErrCodeAdbUnavailable         = "ADB_UNAVAILABLE"
	ErrCodeAndroidWebViewNotFound = "ANDROID_WEBVIEW_NOT_FOUND"
	ErrCodeAndroidWebViewDebugOff = "ANDROID_WEBVIEW_DEBUG_OFF"
	ErrCodeAdbForwardFailed       = "ADB_FORWARD_FAILED"
	ErrCodeCdpDiscoveryFailed     = "CDP_DISCOVERY_FAILED"
)

var (
	androidAdbCommandTimeout = 10 * time.Second
	androidCdpPollTimeout    = 3 * time.Second
	androidCdpPollInterval   = 150 * time.Millisecond
	pickFreeLocalPortFn      = pickFreeLocalPort
)

// androidWebViewError represents a structured failure before any browser action is dispatched.
type androidWebViewError struct {
	Code    string
	Message string
	Hint    string
}

func (e *androidWebViewError) Error() string {
	return fmt.Sprintf("[%s] %s", e.Code, e.Message)
}

// androidForwardRecord stores an active adb port forward associated with a dsb task.
type androidForwardRecord struct {
	Serial  string `json:"serial"`
	Port    int    `json:"port"`
	Package string `json:"package"`
	Socket  string `json:"socket"`
}

// androidWebViewFailureResponse converts an androidWebViewError into a standard dsb Response
// preserving actionStatus: "not-started" and retrySafe: true.
func androidWebViewFailureResponse(err error) *Response {
	code := ErrCodeCdpDiscoveryFailed
	msg := err.Error()
	hint := ""
	var awErr *androidWebViewError
	if errors.As(err, &awErr) {
		code = awErr.Code
		msg = awErr.Error()
		hint = awErr.Hint
	}
	data := ObjOf(
		"errorCode", code,
		"actionExecuted", false,
		"actionStatus", "not-started",
		"execution", ObjOf(
			"actionStatus", "not-started",
			"retrySafe", true,
		),
	)
	if hint != "" {
		data.Set("hint", hint)
	}
	env := ObjOf(
		"ok", false,
		"code", json.Number("0"),
		"msg", msg,
		"data", data,
	)
	return &Response{
		Status:   200,
		Envelope: env,
		Raw:      EncodeJSON(env, encCompact),
	}
}

// prepareWebViewEndpoint discovers the Android WebView DevTools abstract socket for pkg on serial,
// sets up an adb TCP forward on a free local port, polls CDP discovery, and returns the endpoint
// along with an idempotent cleanup function.
func prepareWebViewEndpoint(serial, pkg string) (string, androidForwardRecord, func(), error) {
	if _, err := exec.LookPath("adb"); err != nil {
		return "", androidForwardRecord{}, nil, &androidWebViewError{
			Code:    ErrCodeAdbUnavailable,
			Message: fmt.Sprintf("adb executable not found in PATH: %v", err),
			Hint:    "Install Android platform-tools and ensure adb is on PATH",
		}
	}

	pids, err := findAndroidPackagePIDs(serial, pkg)
	if err != nil {
		return "", androidForwardRecord{}, nil, err
	}
	if len(pids) == 0 {
		return "", androidForwardRecord{}, nil, &androidWebViewError{
			Code:    ErrCodeAndroidWebViewNotFound,
			Message: fmt.Sprintf("Android process for package %q is not running on device %s", pkg, serial),
			Hint:    "Launch the app on the device and retry",
		}
	}

	socketName, err := findWebViewDevToolsSocket(serial, pids)
	if err != nil {
		return "", androidForwardRecord{}, nil, err
	}
	if socketName == "" {
		return "", androidForwardRecord{}, nil, &androidWebViewError{
			Code:    ErrCodeAndroidWebViewDebugOff,
			Message: fmt.Sprintf("No webview_devtools_remote socket found for package %q (pids=%s)", pkg, strings.Join(pids, ",")),
			Hint:    "App 需在 debug 构建里调用 WebView.setWebContentsDebuggingEnabled(true) 并确保 WebView 已创建",
		}
	}

	port, err := pickFreeLocalPortFn()
	if err != nil {
		return "", androidForwardRecord{}, nil, &androidWebViewError{
			Code:    ErrCodeAdbForwardFailed,
			Message: fmt.Sprintf("Failed to allocate local port for adb forward: %v", err),
			Hint:    "Check local loopback port availability and retry",
		}
	}

	localSpec := fmt.Sprintf("tcp:%d", port)
	remoteSpec := "localabstract:" + socketName
	if out, runErr := runAdb(serial, "forward", localSpec, remoteSpec); runErr != nil {
		if isAdbTransportError(out, runErr) {
			return "", androidForwardRecord{}, nil, &androidWebViewError{
				Code:    ErrCodeAdbUnavailable,
				Message: fmt.Sprintf("adb forward failed because device %s is unavailable: %s", serial, compactAdbError(out, runErr)),
				Hint:    "Check USB/adb connection with `adb devices` and retry",
			}
		}
		return "", androidForwardRecord{}, nil, &androidWebViewError{
			Code:    ErrCodeAdbForwardFailed,
			Message: fmt.Sprintf("adb forward %s %s failed: %s", localSpec, remoteSpec, compactAdbError(out, runErr)),
			Hint:    "Verify device connection and re-run attach",
		}
	}

	var once sync.Once
	cleanup := func() {
		once.Do(func() {
			_, _ = runAdb(serial, "forward", "--remove", localSpec)
		})
	}

	endpoint, err := discoverForwardedCdpEndpoint(port, androidCdpPollTimeout)
	if err != nil {
		cleanup()
		return "", androidForwardRecord{}, nil, err
	}

	rec := androidForwardRecord{
		Serial:  serial,
		Port:    port,
		Package: pkg,
		Socket:  socketName,
	}
	return endpoint, rec, cleanup, nil
}

func runAdb(serial string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), androidAdbCommandTimeout)
	defer cancel()
	fullArgs := make([]string, 0, len(args)+2)
	if serial != "" {
		fullArgs = append(fullArgs, "-s", serial)
	}
	fullArgs = append(fullArgs, args...)
	cmd := exec.CommandContext(ctx, "adb", fullArgs...)
	raw, err := cmd.CombinedOutput()
	return strings.TrimSpace(string(raw)), err
}

func isAdbTransportError(output string, err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, exec.ErrNotFound) {
		return true
	}
	lower := strings.ToLower(output + " " + err.Error())
	for _, needle := range []string{
		"not found",
		"device offline",
		"device unauthorized",
		"no devices",
		"cannot connect to daemon",
		"daemon not running",
		"protocol fault",
		"closed",
	} {
		if strings.Contains(lower, needle) {
			return true
		}
	}
	return false
}

func compactAdbError(output string, err error) string {
	if output != "" {
		return strings.ReplaceAll(output, "\r\n", " ")
	}
	if err != nil {
		return err.Error()
	}
	return "unknown error"
}

func findAndroidPackagePIDs(serial, pkg string) ([]string, error) {
	out, err := runAdb(serial, "shell", "pidof", pkg)
	if err != nil && isAdbTransportError(out, err) {
		return nil, &androidWebViewError{
			Code:    ErrCodeAdbUnavailable,
			Message: fmt.Sprintf("adb cannot reach device %s: %s", serial, compactAdbError(out, err)),
			Hint:    "Check USB/adb connection with `adb devices` and retry",
		}
	}
	if pids := parsePIDTokens(out); len(pids) > 0 {
		return pids, nil
	}

	// Fallback to `ps -A` when `pidof` returns empty or is unavailable.
	psOut, psErr := runAdb(serial, "shell", "ps", "-A")
	if psErr != nil && isAdbTransportError(psOut, psErr) {
		return nil, &androidWebViewError{
			Code:    ErrCodeAdbUnavailable,
			Message: fmt.Sprintf("adb cannot reach device %s: %s", serial, compactAdbError(psOut, psErr)),
			Hint:    "Check USB/adb connection with `adb devices` and retry",
		}
	}
	return parsePIDsFromPS(psOut, pkg), nil
}

func parsePIDTokens(text string) []string {
	var pids []string
	seen := map[string]bool{}
	for _, field := range strings.Fields(text) {
		if _, err := strconv.Atoi(field); err == nil && !seen[field] {
			seen[field] = true
			pids = append(pids, field)
		}
	}
	return pids
}

func parsePIDsFromPS(psOutput, pkg string) []string {
	var pids []string
	seen := map[string]bool{}
	for _, line := range strings.Split(psOutput, "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		name := fields[len(fields)-1]
		if name != pkg && !strings.HasPrefix(name, pkg+":") {
			continue
		}
		pid := fields[1]
		if _, err := strconv.Atoi(pid); err == nil && !seen[pid] {
			seen[pid] = true
			pids = append(pids, pid)
		}
	}
	return pids
}

func findWebViewDevToolsSocket(serial string, pids []string) (string, error) {
	out, err := runAdb(serial, "shell", "cat", "/proc/net/unix")
	if err != nil && isAdbTransportError(out, err) {
		return "", &androidWebViewError{
			Code:    ErrCodeAdbUnavailable,
			Message: fmt.Sprintf("adb cannot inspect /proc/net/unix on %s: %s", serial, compactAdbError(out, err)),
			Hint:    "Check USB/adb connection with `adb devices` and retry",
		}
	}
	wanted := make([]string, 0, len(pids))
	for _, pid := range pids {
		wanted = append(wanted, "webview_devtools_remote_"+pid)
	}
	match := ""
	for _, field := range strings.Fields(out) {
		for _, socketName := range wanted {
			if field == "@"+socketName {
				if match != "" && match != socketName {
					return "", &androidWebViewError{Code: ErrCodeCdpDiscoveryFailed, Message: "Multiple WebView sockets; inspect the intended process and forward its socket explicitly"}
				}
				match = socketName
			}
		}
	}
	return match, nil
}

func pickFreeLocalPort() (int, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	defer ln.Close()
	addr, ok := ln.Addr().(*net.TCPAddr)
	if !ok {
		return 0, fmt.Errorf("unexpected listener address %T", ln.Addr())
	}
	return addr.Port, nil
}

func discoverForwardedCdpEndpoint(port int, timeout time.Duration) (string, error) {
	// Bypass HTTP_PROXY/HTTPS_PROXY for loopback CDP discovery.
	httpClient := &http.Client{
		Timeout:   1 * time.Second,
		Transport: &http.Transport{Proxy: nil},
	}
	baseURL := fmt.Sprintf("http://127.0.0.1:%d", port)
	deadline := time.Now().Add(timeout)
	var lastErr string

	for {
		if wsURL, err := probeCdpVersion(httpClient, baseURL); err == nil && wsURL != "" {
			return wsURL, nil
		} else if err != nil {
			lastErr = err.Error()
		}

		if wsURL, err := probeCdpList(httpClient, baseURL); err == nil && wsURL != "" {
			return wsURL, nil
		} else if err != nil && lastErr == "" {
			lastErr = err.Error()
		}

		if time.Now().After(deadline) {
			break
		}
		time.Sleep(androidCdpPollInterval)
	}

	return "", &androidWebViewError{
		Code:    ErrCodeCdpDiscoveryFailed,
		Message: fmt.Sprintf("CDP discovery failed at %s within %s (%s)", baseURL, timeout, lastErr),
		Hint:    "Ensure the WebView page is loaded and re-run attach",
	}
}

func probeCdpVersion(client *http.Client, baseURL string) (string, error) {
	resp, err := client.Get(baseURL + "/json/version")
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("/json/version HTTP %d", resp.StatusCode)
	}
	var payload map[string]any
	if err := json.Unmarshal(body, &payload); err != nil {
		return "", fmt.Errorf("/json/version invalid JSON: %v", err)
	}
	ws, _ := payload["webSocketDebuggerUrl"].(string)
	ws = strings.TrimSpace(ws)
	if ws == "" {
		return "", fmt.Errorf("/json/version missing webSocketDebuggerUrl")
	}
	return ws, nil
}

func probeCdpList(client *http.Client, baseURL string) (string, error) {
	resp, err := client.Get(baseURL + "/json/list")
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 256*1024))
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("/json/list HTTP %d", resp.StatusCode)
	}
	var items []map[string]any
	if err := json.Unmarshal(body, &items); err != nil {
		return "", fmt.Errorf("/json/list invalid JSON: %v", err)
	}
	page := ""
	for _, item := range items {
		ws, _ := item["webSocketDebuggerUrl"].(string)
		ws = strings.TrimSpace(ws)
		if ws == "" {
			continue
		}
		if typ, _ := item["type"].(string); typ == "page" {
			if page != "" {
				return "", fmt.Errorf("multiple pages without a browser endpoint; refusing to select the first")
			}
			page = ws
		}
	}
	if page != "" {
		return page, nil
	}
	return "", fmt.Errorf("/json/list has no webSocketDebuggerUrl")
}

// --- Cross-process adb forward persistence (for attach -> close lifecycle) ---

func androidForwardsFilePath() (string, error) {
	if override := strings.TrimSpace(os.Getenv("DSB_ANDROID_FORWARDS_PATH")); override != "" {
		return override, nil
	}
	cfgPath, err := configFilePath()
	if err != nil {
		return "", err
	}
	return filepath.Join(filepath.Dir(cfgPath), "android-forwards.json"), nil
}

func loadAndroidForwards() (map[string]androidForwardRecord, string) {
	path, err := androidForwardsFilePath()
	if err != nil {
		return map[string]androidForwardRecord{}, ""
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return map[string]androidForwardRecord{}, path
	}
	records := map[string]androidForwardRecord{}
	_ = json.Unmarshal(data, &records)
	return records, path
}

func writeAndroidForwards(path string, records map[string]androidForwardRecord) {
	if path == "" {
		return
	}
	if len(records) == 0 {
		_ = os.Remove(path)
		return
	}
	_ = os.MkdirAll(filepath.Dir(path), 0o755)
	raw, err := json.MarshalIndent(records, "", "  ")
	if err != nil {
		return
	}
	_ = os.WriteFile(path, append(raw, '\n'), 0o600)
}

func saveAndroidForward(taskID int, rec androidForwardRecord) {
	records, path := loadAndroidForwards()
	key := strconv.Itoa(taskID)
	if prev, ok := records[key]; ok && (prev.Serial != rec.Serial || prev.Port != rec.Port) && prev.Port > 0 {
		_, _ = runAdb(prev.Serial, "forward", "--remove", fmt.Sprintf("tcp:%d", prev.Port))
	}
	records[key] = rec
	writeAndroidForwards(path, records)
}

func cleanupAndroidForwardForTask(taskID int) {
	records, path := loadAndroidForwards()
	key := strconv.Itoa(taskID)
	rec, ok := records[key]
	if !ok {
		return
	}
	if rec.Port > 0 {
		_, _ = runAdb(rec.Serial, "forward", "--remove", fmt.Sprintf("tcp:%d", rec.Port))
	}
	delete(records, key)
	writeAndroidForwards(path, records)
}

func cleanupAllAndroidForwards() {
	records, path := loadAndroidForwards()
	if len(records) == 0 {
		return
	}
	for _, rec := range records {
		if rec.Port > 0 {
			_, _ = runAdb(rec.Serial, "forward", "--remove", fmt.Sprintf("tcp:%d", rec.Port))
		}
	}
	writeAndroidForwards(path, nil)
}

// startAndroid owns the local adb forward; the server script owns the browser operation.
func startAndroid(client *Client, args *Args, out *Printer) (int, error) {
	var endpoint string
	var forwardRec androidForwardRecord
	var cleanup func()

	if args.Endpoint != nil && *args.Endpoint != "" {
		endpoint = *args.Endpoint
	} else {
		var err error
		endpoint, forwardRec, cleanup, err = prepareWebViewEndpoint(*args.AdbSerial, *args.AndroidPackage)
		if err != nil {
			response := androidWebViewFailureResponse(err)
			value, handled, prepErr := prepare(response, args, out)
			if prepErr != nil {
				return 0, prepErr
			}
			if !handled {
				if out.Mode == "json" {
					out.JSON(value)
				} else {
					out.Response(response, args.Command, false, 0, false, nil)
				}
			}
			return verdict(response), nil
		}
	}

	params := ObjOf("endpoint", endpoint)
	if args.Replace {
		params.Set("replace", true)
	}
	if args.TargetID != nil {
		params.Set("targetId", *args.TargetID)
	}
	if args.TargetURL != nil {
		params.Set("url", *args.TargetURL)
	}
	code := "return await browserUse.attach(browserUse.args)"
	if args.ListTargets {
		code = "return await browserUse.targets(browserUse.args)"
	}
	client.AutoStart = false
	response, err := client.Command("run_script", ObjOf("code", code, "args", params), nil, 0, "run_script")
	if err != nil {
		if args.Replace && cleanup != nil {
			return 0, transportErrorf("replacement outcome unknown; verify binding before retrying, retained candidate forward tcp:%d: %v", forwardRec.Port, err)
		}
		if cleanup != nil {
			cleanup()
		}
		return 0, err
	}
	if cleanup != nil {
		if response.Ok() && !args.ListTargets {
			if args.Replace && objGet(objGet(response.Data(), "result"), "ok") != true {
				return 0, transportErrorf("replacement not confirmed; verify binding before retrying, retained candidate forward tcp:%d", forwardRec.Port)
			}
			saveAndroidForward(client.TaskID, forwardRec)
		} else {
			cleanup()
		}
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if !handled {
		if out.Mode == "json" {
			// Keep --select and --out paths relative to the original run_script envelope.
			out.JSON(value)
		} else if response.Ok() {
			result := &Response{Envelope: objGet(response.Data(), "result"), ElapsedMs: response.ElapsedMs}
			label := "attach"
			if args.ListTargets {
				label = "targets"
			}
			if !result.Ok() || (args.ListTargets && asArray(objGet(result.Data(), "targets")) == nil) {
				return 0, transportErrorf("missing Android %s receipt; inspect the task before retrying", label)
			}
			if args.Raw && !args.Compact {
				out.JSON(result.Envelope)
			} else {
				out.Response(result, label, false, 0, false, nil)
			}
		} else {
			out.Response(response, args.Command, false, 0, false, nil)
		}
	}
	return verdict(response), nil
}
