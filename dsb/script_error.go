package main

import (
	"fmt"
	"io"
	"strings"
	"unicode"
)

func scriptDiagnostics(w io.Writer, data Value) {
	for _, key := range []string{"vm", "execution"} {
		if v := objGet(data, key); v != nil {
			fmt.Fprintf(w, "%s %s\n", key, EncodeJSON(v, encCompact))
		}
	}
}

func printScriptError(w io.Writer, message string, data Value, verbose bool) {
	step, code := objGet(data, "failedStep"), objStr(data, "errorCode")
	n, method := objGet(step, "step"), objStr(step, "method")
	if code == "" {
		code = "SCRIPT_ERROR"
	}
	if n == nil {
		n = 1
	}
	if method == "" {
		method = "script"
	}
	line, _, _ := strings.Cut(strings.TrimSpace(message), "\n")
	fmt.Fprintf(w, "error %s at step %v %s: %s\n", code, n, method, line)
	for _, s := range asArray(objGet(data, "steps")) {
		fmt.Fprintf(w, "%v %s", objGet(s, "step"), objStr(s, "method"))
		if p := asObj(objGet(s, "params")); p != nil {
			for _, k := range p.Keys() {
				v := objGet(p, k)
				text := EncodeJSON(v, encCompact)
				if str, ok := v.(string); ok && !strings.Contains(str, " ") && strings.IndexFunc(str, unicode.IsControl) < 0 {
					text = str
				}
				fmt.Fprintf(w, " %s=%s", k, text)
			}
		}
		status := "unknown"
		if ok, set := objBool(s, "ok"); set {
			if ok {
				status = "ok"
			} else {
				status = "failed"
			}
		}
		fmt.Fprintf(w, " %s", status)
		if ms := objGet(s, "ms"); ms != nil {
			fmt.Fprintf(w, " %vms", ms)
		}
		fmt.Fprintln(w)
	}
	if frame := objStr(data, "frame"); frame != "" {
		fmt.Fprintln(w, frame)
	}
	if state := objGet(data, "state"); state != nil {
		fmt.Fprintf(w, "state url=%s title=%q tabs=%d\n", objStr(state, "url"), objStr(state, "title"), len(asArray(objGet(state, "tabs"))))
		if text := objStr(state, "text"); text != "" {
			fmt.Fprintln(w, compactText(text, 1000))
		}
	}
	if objStr(data, "actionStatus") == "unknown" || objGet(data, "workerRunning") == true {
		fmt.Fprintln(w, "Action outcome uncertain; observe before repeating.")
	}
	if verbose {
		scriptDiagnostics(w, data)
	}
}
