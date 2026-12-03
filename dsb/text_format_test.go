package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestHealthDefaultTextAndExplicitJSON(t *testing.T) {
	env := `{"code":1,"ok":true,"data":{"port":10049,"name":"playwright-server","commit":"dcced44327dc3c16557cfb83dd0b9f315cd1a836","startedAt":"2026-12-01T16:52:39.795Z","pid":"12713","jar":"/Users/ping/code/project/backend.jar"}}`
	code, out, _ := runWithStreams(t, env, "health")
	if code != ExitOK {
		t.Fatalf("exit=%d out=%q", code, out)
	}
	if strings.HasPrefix(strings.TrimSpace(out), "{") {
		t.Fatalf("expected plain text, got JSON: %q", out)
	}
	for _, want := range []string{"health OK", "port=10049", "pid=12713", "commit=dcced44"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in %q", want, out)
		}
	}
	for _, unwanted := range []string{"backend.jar", "playwright-server", "dcced44327dc3c16557cfb83dd0b9f315cd1a836"} {
		if strings.Contains(out, unwanted) {
			t.Errorf("redundant %q should be omitted from %q", unwanted, out)
		}
	}

	// Explicit --json still emits full JSON envelope.
	code, jout, _ := runWithStreams(t, env, "health", "--json")
	if code != ExitOK || !strings.HasPrefix(strings.TrimSpace(jout), "{") || !strings.Contains(jout, "backend.jar") {
		t.Fatalf("--json failed: code=%d out=%q", code, jout)
	}
}

func TestTasksDefaultText(t *testing.T) {
	emptyEnv := `{"code":1,"ok":true,"data":{"count":0,"sideBrowsers":[],"tasks":[]}}`
	code, out, _ := runWithStreams(t, emptyEnv, "tasks")
	if code != ExitOK || strings.TrimSpace(out) != "tasks: 0" {
		t.Fatalf("empty tasks: code=%d out=%q", code, out)
	}

	nonEmptyEnv := `{"code":1,"ok":true,"data":{"count":1,"tasks":[{"id":"2003","browser":{"mode":"external-cdp","targetId":"69E5","page":{"title":"MiWang","currentUrl":"http://tauri.localhost/mobile/message"}}}]}}`
	code, out, _ = runWithStreams(t, nonEmptyEnv, "tasks")
	if code != ExitOK {
		t.Fatalf("code=%d out=%q", code, out)
	}
	for _, want := range []string{"tasks: 1", "id=2003", "mode=external-cdp", "target=69E5", "title=MiWang", "url=http://tauri.localhost/mobile/message"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in %q", want, out)
		}
	}
}

func TestPageDiagnosticsPrunesEmptyAndZeroCounts(t *testing.T) {
	env := `{"code":1,"ok":true,"data":{"pageErrors":[],"failedRequestCount":0,"httpErrors":[],"findings":["没有发现失败的请求或错误。"],"cspViolations":[],"consoleErrors":["error: TypeError"],"url":"http://127.0.0.1:16204/mobile/login","recordedSince":"1796288346652","failedRequests":[],"page":{"readyState":"complete","title":"MiWang","bodyTextLength":114},"httpErrorCount":0}}`
	code, out, _ := runWithStreams(t, env, "run", "get_page_diagnostics")
	if code != ExitOK {
		t.Fatalf("code=%d out=%q", code, out)
	}
	if strings.Contains(out, "{") || strings.Contains(out, "}") {
		t.Fatalf("expected plain text without JSON braces: %q", out)
	}
	for _, want := range []string{"get_page_diagnostics OK", "url=http://127.0.0.1:16204/mobile/login", "findings: 没有发现失败的请求或错误。", "consoleErrors: error: TypeError", "page: readyState=complete title=MiWang bodyTextLength=114"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in %q", want, out)
		}
	}
	for _, redundant := range []string{"pageErrors", "failedRequestCount", "httpErrors", "cspViolations", "recordedSince", "failedRequests", "httpErrorCount"} {
		if strings.Contains(out, redundant) {
			t.Errorf("redundant field %q should be pruned from %q", redundant, out)
		}
	}
}

func TestJSDefaultTextStripsMetadata(t *testing.T) {
	strEnv := `{"ok":true,"code":1,"data":{"result":"clicked","awaited":true,"evalTimeoutMs":"60000","environmentIdentity":{"mode":"external-cdp","product":"99.0"}}}`
	code, out, _ := runWithStreams(t, strEnv, "js", "1+1")
	if code != ExitOK || strings.TrimSpace(out) != "clicked" {
		t.Fatalf("expected bare plain-text string result, got code=%d out=%q", code, out)
	}

	arrEnv := `{"ok":true,"code":1,"data":{"result":[{"notice":"验证码不正确","next":"ready to retry"},{"notice":"邮箱已存在","next":"ready to retry"}],"awaited":true,"evalTimeoutMs":"60000"}}`
	code, out, _ = runWithStreams(t, arrEnv, "js", "[]")
	if code != ExitOK {
		t.Fatalf("code=%d out=%q", code, out)
	}
	if strings.Contains(out, "{") || strings.Contains(out, "awaited") || strings.Contains(out, "evalTimeoutMs") {
		t.Fatalf("unexpected JSON or metadata in js output: %q", out)
	}
	if !strings.Contains(out, "- notice=验证码不正确 next=ready to retry") {
		t.Fatalf("unexpected formatted array: %q", out)
	}
}

func TestBatchDefaultTextFormat(t *testing.T) {
	env := `{"ok":true,"code":1,"data":{"succeeded":2,"failed":0,"results":[{"index":0,"command":"input_text","ok":true,"data":{"actionStatus":"completed","awaited":true}},{"index":1,"command":"execute_js","ok":true,"data":{"result":"done","awaited":true,"evalTimeoutMs":"60000"}}]}}`
	code, out, _ := runWithStreams(t, env, "run", "commands")
	if code != ExitOK {
		t.Fatalf("code=%d out=%q", code, out)
	}
	if strings.Contains(out, "{") || strings.Contains(out, "evalTimeoutMs") || strings.Contains(out, "awaited") {
		t.Fatalf("expected concise text without JSON or metadata: %q", out)
	}
	for _, want := range []string{"commands OK", "[0] input_text OK", "[1] execute_js OK", "result=done"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in %q", want, out)
		}
	}
}

func TestTargetsFailureNoDuplicateActionStatus(t *testing.T) {
	env := `{"ok":false,"code":0,"msg":"[ANDROID_WEBVIEW_DEBUG_OFF] No socket","data":{"errorCode":"ANDROID_WEBVIEW_DEBUG_OFF","actionExecuted":false,"actionStatus":"not-started","execution":{"actionStatus":"not-started","retrySafe":true},"hint":"Enable WebView debugging"}}`
	code, out, _ := runWithStreams(t, env, "targets", "--endpoint", "http://127.0.0.1:9222")
	if code != ExitBusiness {
		t.Fatalf("code=%d out=%q", code, out)
	}
	if strings.Contains(out, "{") || strings.Contains(out, "actionExecuted") || strings.Contains(out, "retrySafe") {
		t.Fatalf("redundant failure fields present: %q", out)
	}
	if !strings.Contains(out, "targets FAIL") || !strings.Contains(out, "hint: Enable WebView debugging") {
		t.Fatalf("missing failure details: %q", out)
	}
}

func TestOutDefaultPlainTextAndExplicitJSON(t *testing.T) {
	batchEnv := `{"ok":false,"code":0,"msg":"step failed","data":{"succeeded":1,"failed":1,"results":[{"index":0,"command":"go_to_url","ok":true,"data":{"url":"http://127.0.0.1/test","awaited":true}},{"index":1,"command":"execute_js","ok":false,"msg":"boom","data":{"actionStatus":"unknown","evalTimeoutMs":"60000"}}]}}`
	dir := t.TempDir()

	// Default --out (even with .json extension) writes plain text without JSON braces.
	plainPath := filepath.Join(dir, "batch-out.json")
	code, out, _ := runWithStreams(t, batchEnv, "run", "commands", "--out", plainPath)
	if code != ExitBusiness {
		t.Fatalf("code=%d out=%q", code, out)
	}
	raw, err := os.ReadFile(plainPath)
	if err != nil {
		t.Fatalf("read plain out: %v", err)
	}
	text := string(raw)
	if strings.Contains(text, "{") || strings.Contains(text, "evalTimeoutMs") || strings.Contains(text, "awaited") {
		t.Fatalf("expected plain text without JSON or noisy metadata, got:\n%s", text)
	}
	for _, want := range []string{"commands FAIL", "[0] go_to_url OK", "[1] execute_js FAIL", "msg=boom"} {
		if !strings.Contains(text, want) {
			t.Errorf("missing %q in:\n%s", want, text)
		}
	}

	// Explicit --json --out writes full JSON envelope.
	jsonPath := filepath.Join(dir, "batch-explicit.json")
	code, _, _ = runWithStreams(t, batchEnv, "run", "commands", "--json", "--out", jsonPath)
	if code != ExitBusiness {
		t.Fatalf("--json --out code=%d", code)
	}
	jraw, err := os.ReadFile(jsonPath)
	if err != nil {
		t.Fatalf("read json out: %v", err)
	}
	if !strings.HasPrefix(strings.TrimSpace(string(jraw)), "{") || !strings.Contains(string(jraw), `"evalTimeoutMs"`) {
		t.Fatalf("expected raw JSON envelope with --json --out, got:\n%s", string(jraw))
	}
}

func TestLastAndReportDefaultPlainText(t *testing.T) {
	dir := t.TempDir()
	writeTaskRecord(t, dir, "001", `{"id":1,"method":"get_title"}`, `{"ok":true,"data":{"title":"Hello","awaited":true}}`)

	// dsb last without --json -> plain text
	client := &Client{TaskID: 1, RecordDir: dir}
	args, err := parseArgs([]string{"last"})
	if err != nil {
		t.Fatal(err)
	}
	stdout, stderr := &strings.Builder{}, &strings.Builder{}
	printer := NewPrinter(args)
	printer.Out, printer.ErrOut = stdout, stderr
	if code, err := cmdLast(client, args, printer); err != nil || code != ExitOK {
		t.Fatalf("cmdLast default: code=%d err=%v", code, err)
	}
	if strings.Contains(stdout.String(), "{") || !strings.Contains(stdout.String(), "title=Hello") {
		t.Fatalf("expected plain text from dsb last, got: %q", stdout.String())
	}

	// dsb report without --json -> plain text
	rArgs, err := parseArgs([]string{"report"})
	if err != nil {
		t.Fatal(err)
	}
	rOut, rErr := &strings.Builder{}, &strings.Builder{}
	rPrinter := NewPrinter(rArgs)
	rPrinter.Out, rPrinter.ErrOut = rOut, rErr
	if code, err := cmdReport(client, rArgs, rPrinter); err != nil || code != ExitOK {
		t.Fatalf("cmdReport default: code=%d err=%v", code, err)
	}
	if strings.Contains(rOut.String(), "{") || !strings.Contains(rOut.String(), "report dir=") || !strings.Contains(rOut.String(), "1. get_title success") {
		t.Fatalf("expected plain text from dsb report, got: %q", rOut.String())
	}
}
