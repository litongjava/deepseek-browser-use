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

func runScriptTest(t *testing.T, src string, options ...string) (int, string, string) {
	t.Helper()
	file := filepath.Join(t.TempDir(), "test script.js")
	if err := os.WriteFile(file, []byte(src), 0o600); err != nil {
		t.Fatal(err)
	}
	args, err := parseArgs(append([]string{"script", file, "--no-record"}, options...))
	if err != nil {
		t.Fatal(err)
	}
	c, err := buildClient(args)
	if err != nil {
		t.Fatal(err)
	}
	var stdout, stderr strings.Builder
	out := NewPrinter(args)
	out.Out, out.ErrOut = &stdout, &stderr
	code, err := dispatch(c, args, out)
	code = report(code, err, out)
	return code, strings.TrimSpace(stdout.String()), strings.TrimSpace(stderr.String())
}

func TestScriptBranchAndErrors(t *testing.T) {
	var methods []string
	t.Setenv("DSB_TASK_ID", "87654")
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		req, err := DecodeJSON(string(b))
		params := objGet(req, "params")
		if err != nil || r.URL.Path != pathCommand || pyStr(objGet(req, "id")) != "87654" || objGet(params, "sensitive") != true {
			t.Errorf("unexpected request: %s %s", r.URL.Path, b)
		}
		method := objStr(req, "method")
		methods = append(methods, method)
		switch method {
		case "get_browser_state":
			io.WriteString(w, `{"ok":true,"data":{"title":"Ready"}}`)
		case "execute_js":
			if objStr(params, "body") != "document.title" {
				t.Errorf("bad params: %s", b)
			}
			io.WriteString(w, `{"ok":true,"data":{"result":"done"}}`)
		default:
			io.WriteString(w, `{"ok":false,"code":0,"msg":"button absent","data":{"errorCode":"NOT_FOUND"}}`)
		}
	}))
	defer server.Close()
	args := []string{"--base-url", server.URL, "--sensitive", "--arg", "expected=Ready"}
	src := `const s = await dsb.state(); dsb.log(s.data.title);
if (s.data.title === dsb.args.expected) return await dsb.js('document.title');
throw new Error('wrong branch')`
	code, out, log := runScriptTest(t, src, args...)
	if code != 0 || out != `"done"` || log != "Ready" {
		t.Fatalf("branch: %d %q %q", code, out, log)
	}
	code, _, log = runScriptTest(t, `await dsb.sleep(0); await dsb.run('click_element_by_selector', {selector:'#ok'})`, args...)
	if code != 2 || !strings.Contains(log, "step 2") || !strings.Contains(log, "NOT_FOUND") || !strings.Contains(log, "button absent") {
		t.Fatalf("method error: %d %q", code, log)
	}
	code, out, log = runScriptTest(t, `try { await dsb.run('missing') } catch(e) { return [e instanceof Error,e.code,e.message,e.step] }`, args...)
	if code != 0 || out != `[true,"NOT_FOUND","button absent",1]` || strings.Join(methods, ",") != "get_browser_state,execute_js,click_element_by_selector,missing" {
		t.Fatalf("sequence: %v; caught error: %d %q %q", methods, code, out, log)
	}
}

func TestScriptOutputs(t *testing.T) {
	file := filepath.Join(t.TempDir(), "out.json")
	src := "const n = dsb.args.n; await dsb.sleep(0); ({answer:n+1})"
	for _, tc := range []struct {
		opts []string
		want string
		code int
	}{
		{nil, `{"answer":42}`, 0},
		{[]string{"--summary"}, `script OK steps=1 result={"answer":42}`, 0},
		{[]string{"--out", file, "--select", "answer"}, "42", 0},
		{[]string{"--select", "absent"}, "null", 3},
	} {
		code, out, log := runScriptTest(t, src, append(tc.opts, "--arg", "n=41")...)
		if out != tc.want || code != tc.code {
			t.Fatalf("%v: %d %q %q", tc.opts, code, out, log)
		}
	}
	b, err := os.ReadFile(file)
	if err != nil || strings.TrimSpace(string(b)) != `{"answer":42}` {
		t.Fatalf("--out: %q %v", b, err)
	}
}

func TestScriptLimits(t *testing.T) {
	for _, tc := range []struct{ src, timeout, want string }{
		{"for(;;) {}", "0.3", "deadline"},
		{"await dsb.sleep(5000)", "0.3", "deadline"},
		{"await dsb.sleep(-1)", "5", "INVALID_PARAMS"},
		{"for(let i=0;i<201;i++) await dsb.sleep(0)", "5", "200 steps"},
		{"await new Promise(()=>{})", "5", "unsettled Promise"},
		{"new ArrayBuffer(64 * 1024 * 1024)", "5", "memory"},
		{"await import('./private.js')", "5", "private.js"},
		{"throw new Error('local error')", "5", "local error"},
	} {
		t.Run(fmt.Sprint(tc.src), func(t *testing.T) {
			code, _, log := runScriptTest(t, tc.src, "--timeout", tc.timeout)
			if code != 2 || !strings.Contains(log, "step ") || !strings.Contains(log, tc.want) {
				t.Fatalf("%d %q", code, log)
			}
		})
	}
}
