package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestThinScriptClient(t *testing.T) {
	for _, tc := range []struct{ body, want string; code int }{
		{`{"ok":true,"data":{"result":17,"stepCount":3}}`, "17", 0},
		{`{"ok":false,"msg":"run_script: unsupported method"}`, "update/restart the server", 2},
		{`{"ok":false,"msg":"counter missing","data":{"failedStep":{"step":3}}}`, "error SCRIPT_ERROR at step 3 script: counter missing", 2},
		{`not JSON`, "", 1},
	} {
		calls := 0
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			calls++
			b, _ := io.ReadAll(r.Body)
			req, _ := DecodeJSON(string(b)); p := objGet(req, "params")
			if objStr(req,"method") != "run_script" || objStr(p,"code") != "return browserUse.args.n" || pyStr(objGet(objGet(p,"args"),"n")) != "17" { t.Error("wrong script payload") }
			io.WriteString(w, tc.body)
		}))
		a, err := parseArgs([]string{"--base-url", server.URL, "-e", "return browserUse.args.n", "--arg", "n=17", "--no-record"}); if err != nil { t.Fatal(err) }
		c, err := buildClient(a); if err != nil { t.Fatal(err) }
		var text strings.Builder
		out := NewPrinter(a); out.Out, out.ErrOut = &text, &text
		code, err := cmdScript(c,a,out); code = report(code,err); server.Close()
		if calls != 1 || code != tc.code || !strings.Contains(text.String(),tc.want) { t.Fatalf("calls=%d exit=%d output=%q",calls,code,text.String()) }
	}
}

func TestHealthTextOnThinClient(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, `{"ok":true,"data":{"port":10049,"pid":"12713","commit":"dcced44327dc3c16557cfb83dd0b9f315cd1a836"}}`)
	}))
	defer server.Close()
	a, err := parseArgs([]string{"--base-url", server.URL, "--no-record", "health"})
	if err != nil { t.Fatal(err) }
	c, err := buildClient(a); if err != nil { t.Fatal(err) }
	var text strings.Builder
	out := NewPrinter(a); out.Out = &text
	code, err := dispatch(c, a, out)
	if code != ExitOK || err != nil || !strings.Contains(text.String(), "health OK") || !strings.Contains(text.String(), "commit=dcced44") { t.Fatalf("%d %v: %s", code, err, text.String()) }
}

func TestScriptFailureIsTextNotEnvelope(t *testing.T) {
	data, err := DecodeJSON(`{"errorCode":"MISSING","failedStep":{"step":2,"method":"page.click"},"steps":[{"step":1,"method":"page.goto","params":{"url":"about:blank"},"ok":true,"ms":19}],"state":{"url":"about:blank","title":"Fixture","text":"Counter"},"execution":{"workerRunning":false}}`)
	if err != nil { t.Fatal(err) }
	var w strings.Builder
	printScriptError(&w, "button missing\ninternal stack", data, false)
	want := "error MISSING at step 2 page.click: button missing\n1 page.goto url=about:blank ok 19ms\nstate url=about:blank title=\"Fixture\" tabs=0\nCounter\n"
	if w.String() != want { t.Fatalf("output %q, want %q", w.String(), want) }
}

func TestScriptArgsKeepLargeIntegersExact(t *testing.T) {
	var got string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		req, _ := DecodeJSON(string(b)); got = EncodeJSON(objGet(objGet(req, "params"), "args"), encCompact)
		io.WriteString(w, `{"ok":true,"data":{"result":1}}`)
	}))
	defer server.Close()
	a, err := parseArgs([]string{"--base-url", server.URL, "-e", "return 1", "--no-record",
		"--arg", "a=725772787737866200", "--arg", "b=-9007199254740992", "--arg", "c=9007199254740991",
		"--arg", "d=1.5", "--arg", `e={"id":[725772787737866201,7]}`, "--arg", "f=1e30"}); if err != nil { t.Fatal(err) }
	c, err := buildClient(a); if err != nil { t.Fatal(err) }
	var text strings.Builder
	out := NewPrinter(a); out.Out, out.ErrOut = &text, &text
	if code, err := cmdScript(c, a, out); code != ExitOK || err != nil { t.Fatal(code, err, text.String()) }
	want := `{"a":"725772787737866200","b":"-9007199254740992","c":9007199254740991,"d":1.5,"e":{"id":["725772787737866201",7]},"f":1e30}`
	if got != want { t.Fatalf("args %s, want %s", got, want) }
}
