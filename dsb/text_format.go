package main

import (
	"encoding/json"
	"fmt"
	"strings"
)

const defaultTextOutputLimit = 4000

// redundantDataKeys are transport/envelope metadata fields that add noise to
// human/agent text output. They remain available via --json / --select / --diagnostics.
var redundantDataKeys = map[string]bool{
	"awaited":             true,
	"evalTimeoutMs":       true,
	"environmentIdentity": true,
	"recordedSince":       true,
	"actionExecuted":      true,
	"stage":               true,
	"code":                true,
	"ok":                  true,
}

// summarizeScalarKeys lists scalar keys already printed on the summary header line.
var summarizeScalarKeys = map[string]bool{
	"count": true, "countBlocking": true, "countStrict": true,
	"succeeded": true, "failed": true, "expectFailed": true,
	"seq": true, "status": true, "mode": true, "matched": true,
	"stable": true, "contentReady": true, "newTabOpened": true,
	"closed": true, "elementCount": true, "jobId": true, "step": true,
	"title": true, "url": true, "value": true, "visible": true,
	"enabled": true, "checked": true, "result": true, "actionStatus": true,
	"retrySafe": true, "observationComplete": true, "snapshotConsistent": true,
	"indicesUsable": true, "screenshot": true,
}

// isScalarValue reports whether value is a JSON scalar (string, bool, number, nil).
func isScalarValue(value Value) bool {
	switch value.(type) {
	case nil, string, bool, json.Number, int, int64, float64:
		return true
	default:
		return false
	}
}

// isZeroCount reports whether key is a "*Count" field with numeric value 0.
func isZeroCount(key string, value Value) bool {
	if !strings.HasSuffix(key, "Count") {
		return false
	}
	switch n := value.(type) {
	case json.Number:
		return string(n) == "0"
	case int:
		return n == 0
	case float64:
		return n == 0
	default:
		return false
	}
}

// pruneRedundantData removes empty/noisy metadata fields from response data for text display.
func pruneRedundantData(data Value, ok bool, skipHeaderScalars bool) Value {
	redacted := redactCookieRecords(data)
	obj := asObj(redacted)
	if obj == nil {
		return redacted
	}
	out := NewObj()
	outerActionStatus := objStr(obj, "actionStatus")
	for _, key := range obj.keys {
		val := obj.vals[key]
		if redundantDataKeys[key] {
			continue
		}
		if val == nil || isEmptyJSON(val) {
			continue
		}
		if isZeroCount(key, val) {
			continue
		}
		if ok && key == "engineHonored" {
			if flag, isBool := val.(bool); isBool && flag {
				continue
			}
		}
		if key == "available" {
			if flag, isBool := val.(bool); isBool && flag {
				continue
			}
		}
		if key == "retrySafe" {
			if flag, isBool := val.(bool); isBool && (ok || flag) {
				continue
			}
		}
		if key == "execution" {
			if execObj := asObj(val); execObj != nil {
				filtered := NewObj()
				for _, ek := range execObj.keys {
					ev := execObj.vals[ek]
					if ev == nil || isEmptyJSON(ev) {
						continue
					}
					if ek == "actionStatus" && (pyStr(ev) == outerActionStatus || (ok && pyStr(ev) == "completed")) {
						continue
					}
					if ek == "retrySafe" {
						if flag, isBool := ev.(bool); isBool && (ok || flag) {
							continue
						}
					}
					filtered.Set(ek, ev)
				}
				if filtered.Len() == 0 {
					continue
				}
				val = filtered
			}
		}
		if skipHeaderScalars && summarizeScalarKeys[key] && isScalarValue(val) {
			continue
		}
		out.Set(key, val)
	}
	if out.Len() == 0 {
		return nil
	}
	return out
}

// formatTextValue renders a Value as concise, human/agent-readable plain text
// without JSON braces or quotes, truncated to maxChars runes when maxChars > 0.
func formatTextValue(value Value, indent int, maxChars int) string {
	var b strings.Builder
	writeTextValue(&b, redactCookieRecords(value), indent)
	text := strings.TrimRight(b.String(), "\n")
	if maxChars > 0 {
		runes := []rune(text)
		if len(runes) > maxChars {
			return string(runes[:maxChars]) + "\n...(truncated; use --select/--out or dsb last)"
		}
	}
	return text
}

func writeTextValue(b *strings.Builder, value Value, indent int) {
	pad := strings.Repeat("  ", indent)
	switch typed := value.(type) {
	case nil:
		b.WriteString(pad + "null\n")
	case string:
		if typed == "" {
			b.WriteString(pad + "\n")
			return
		}
		for _, line := range strings.Split(typed, "\n") {
			b.WriteString(pad + line + "\n")
		}
	case bool:
		if typed {
			b.WriteString(pad + "true\n")
		} else {
			b.WriteString(pad + "false\n")
		}
	case json.Number, int, int64, float64:
		b.WriteString(pad + pyStr(typed) + "\n")
	case []Value:
		if len(typed) == 0 {
			b.WriteString(pad + "(empty)\n")
			return
		}
		if inline, ok := tryInlineScalarSlice(typed, 100); ok {
			b.WriteString(pad + inline + "\n")
			return
		}
		for _, item := range typed {
			if itemObj := asObj(item); itemObj != nil {
				if inline, ok := tryInlineFlatObj(itemObj, 140); ok {
					b.WriteString(pad + "- " + inline + "\n")
					continue
				}
				b.WriteString(pad + "-\n")
				writeTextValue(b, itemObj, indent+1)
				continue
			}
			if isScalarValue(item) {
				s := scalarText(item)
				if strings.Contains(s, "\n") {
					lines := strings.Split(s, "\n")
					b.WriteString(pad + "- " + lines[0] + "\n")
					for _, l := range lines[1:] {
						b.WriteString(pad + "  " + l + "\n")
					}
				} else {
					b.WriteString(pad + "- " + s + "\n")
				}
				continue
			}
			b.WriteString(pad + "-\n")
			writeTextValue(b, item, indent+1)
		}
	case *Obj:
		if typed == nil || typed.Len() == 0 {
			return
		}
		for _, k := range typed.keys {
			v := typed.vals[k]
			if v == nil || isEmptyJSON(v) {
				continue
			}
			if isScalarValue(v) {
				s := scalarText(v)
				if strings.Contains(s, "\n") {
					b.WriteString(pad + k + ":\n")
					for _, l := range strings.Split(s, "\n") {
						b.WriteString(pad + "  " + l + "\n")
					}
				} else {
					b.WriteString(pad + k + ": " + s + "\n")
				}
				continue
			}
			if subObj := asObj(v); subObj != nil {
				if inline, ok := tryInlineFlatObj(subObj, 120); ok {
					b.WriteString(pad + k + ": " + inline + "\n")
					continue
				}
				b.WriteString(pad + k + ":\n")
				writeTextValue(b, subObj, indent+1)
				continue
			}
			if subArr := asArray(v); subArr != nil {
				if inline, ok := tryInlineScalarSlice(subArr, 100); ok {
					b.WriteString(pad + k + ": " + inline + "\n")
					continue
				}
				b.WriteString(pad + k + ":\n")
				writeTextValue(b, subArr, indent+1)
				continue
			}
			b.WriteString(pad + k + ": " + pyStr(v) + "\n")
		}
	default:
		b.WriteString(pad + pyStr(value) + "\n")
	}
}

func scalarText(value Value) string {
	if value == nil {
		return "null"
	}
	if b, ok := value.(bool); ok {
		if b {
			return "true"
		}
		return "false"
	}
	return pyStr(value)
}

func tryInlineScalarSlice(items []Value, maxLen int) (string, bool) {
	parts := make([]string, 0, len(items))
	total := 0
	for _, item := range items {
		if !isScalarValue(item) {
			return "", false
		}
		s := scalarText(item)
		if strings.ContainsAny(s, "\r\n") {
			return "", false
		}
		total += len(s) + 2
		if total > maxLen {
			return "", false
		}
		parts = append(parts, s)
	}
	return strings.Join(parts, ", "), true
}

func tryInlineFlatObj(obj *Obj, maxLen int) (string, bool) {
	if obj == nil || obj.Len() == 0 || obj.Len() > 8 {
		return "", false
	}
	parts := make([]string, 0, obj.Len())
	total := 0
	for _, k := range obj.keys {
		v := obj.vals[k]
		if v == nil || isEmptyJSON(v) {
			continue
		}
		if !isScalarValue(v) {
			return "", false
		}
		s := scalarText(v)
		if strings.ContainsAny(s, "\r\n") {
			return "", false
		}
		pair := k + "=" + s
		total += len(pair) + 1
		if total > maxLen {
			return "", false
		}
		parts = append(parts, pair)
	}
	if len(parts) == 0 {
		return "", false
	}
	return strings.Join(parts, " "), true
}

// formatCompactInline renders a Value as a single-line plain text snippet
// (key=value pairs instead of raw JSON braces), bounded by limit runes.
func formatCompactInline(value Value, limit int) string {
	redacted := redactCookieRecords(value)
	var raw string
	switch typed := redacted.(type) {
	case nil:
		raw = "null"
	case string, bool, json.Number, int, int64, float64:
		raw = scalarText(typed)
	case *Obj:
		parts := make([]string, 0, typed.Len())
		for _, k := range typed.keys {
			v := typed.vals[k]
			if v == nil || isEmptyJSON(v) {
				continue
			}
			parts = append(parts, k+"="+inlineToken(v))
		}
		raw = "(" + strings.Join(parts, " ") + ")"
	case []Value:
		parts := make([]string, 0, len(typed))
		for _, item := range typed {
			parts = append(parts, inlineToken(item))
		}
		raw = strings.Join(parts, "; ")
	default:
		raw = pyStr(redacted)
	}
	return compactText(raw, limit)
}

func inlineToken(value Value) string {
	switch typed := value.(type) {
	case nil:
		return "null"
	case string, bool, json.Number, int, int64, float64:
		return scalarText(typed)
	case *Obj:
		parts := make([]string, 0, typed.Len())
		for _, k := range typed.keys {
			v := typed.vals[k]
			if v == nil || isEmptyJSON(v) {
				continue
			}
			parts = append(parts, k+"="+inlineToken(v))
		}
		return "(" + strings.Join(parts, " ") + ")"
	case []Value:
		parts := make([]string, 0, len(typed))
		for _, item := range typed {
			parts = append(parts, inlineToken(item))
		}
		return "[" + strings.Join(parts, ", ") + "]"
	default:
		return pyStr(value)
	}
}

// formatHealthText renders `dsb health` as a single concise text line.
func formatHealthText(response *Response) string {
	if !response.Ok() {
		return formatFailHeader("health", response)
	}
	data := asObj(response.Data())
	parts := []string{"health OK"}
	if data != nil {
		if port := healthTextField(data, "port"); port != "" {
			parts = append(parts, "port="+port)
		}
		if pid := healthTextField(data, "pid"); pid != "" {
			parts = append(parts, "pid="+pid)
		}
		if commit := healthTextField(data, "commit"); commit != "" {
			if len(commit) > 7 {
				commit = commit[:7]
			}
			parts = append(parts, "commit="+commit)
		}
		if started := healthTextField(data, "startedAt"); started != "" {
			parts = append(parts, "startedAt="+started)
		}
	}
	return strings.Join(parts, " ")
}

// formatTasksText renders `dsb tasks` as a concise plain-text task list.
func formatTasksText(response *Response) string {
	if !response.Ok() {
		return formatFailHeader("tasks", response)
	}
	data := asObj(response.Data())
	tasks := asArray(objGet(data, "tasks"))
	sideBrowsers := asArray(objGet(data, "sideBrowsers"))
	if len(tasks) == 0 && len(sideBrowsers) == 0 {
		return "tasks: 0"
	}
	var b strings.Builder
	b.WriteString(fmt.Sprintf("tasks: %d\n", len(tasks)))
	for _, item := range tasks {
		id := firstNonEmpty(objStr(item, "id"), objStr(item, "taskId"))
		browser := objGet(item, "browser")
		mode := firstNonEmpty(objStr(item, "mode"), objStr(browser, "mode"))
		url := firstNonEmpty(objStr(item, "url"), objStr(item, "targetUrl"), objStr(objGet(browser, "page"), "currentUrl"), objStr(browser, "url"))
		title := firstNonEmpty(objStr(item, "title"), objStr(objGet(browser, "page"), "title"))
		targetID := firstNonEmpty(objStr(item, "targetId"), objStr(browser, "targetId"))
		parts := []string{"  id=" + id}
		if mode != "" {
			parts = append(parts, "mode="+mode)
		}
		if targetID != "" {
			parts = append(parts, "target="+targetID)
		}
		if title != "" {
			parts = append(parts, "title="+clipStr(title, 40))
		}
		if url != "" {
			parts = append(parts, "url="+url)
		}
		b.WriteString(strings.Join(parts, " ") + "\n")
	}
	if len(sideBrowsers) > 0 {
		b.WriteString(fmt.Sprintf("sideBrowsers: %d\n", len(sideBrowsers)))
		for _, sb := range sideBrowsers {
			b.WriteString("  " + formatCompactInline(sb, 200) + "\n")
		}
	}
	return strings.TrimRight(b.String(), "\n")
}

// formatStartText renders `dsb start` as a single concise plain-text line (no JSON braces or private paths).
func formatStartText(response *Response) string {
	if !response.Ok() {
		return formatFailWithHint("start", response, false)
	}
	info := compactBrowserInfo(response.Data())
	obj := asObj(info)
	parts := []string{fmt.Sprintf("start OK %dms", response.ElapsedMs)}
	if obj != nil {
		for _, k := range obj.keys {
			v := obj.vals[k]
			if v == nil || isEmptyJSON(v) {
				continue
			}
			if k == "engineHonored" {
				if flag, isBool := v.(bool); isBool && flag {
					continue
				}
			}
			// Avoid duplicating effectiveBrowser when equal to type.
			if k == "effectiveBrowser" && objStr(obj, "type") == pyStr(v) {
				continue
			}
			parts = append(parts, k+"="+scalarText(v))
		}
	}
	return strings.Join(parts, " ")
}

// formatAttachText renders `dsb attach` concisely in plain text.
func formatAttachText(response *Response, compact bool) string {
	if !response.Ok() {
		if compact {
			return formatCompactAttachOrTargetsFailure("attach", response)
		}
		return formatFailWithHint("attach", response, true)
	}
	data := response.Data()
	browser := objGet(data, "browser")
	page := objGet(browser, "page")
	attachment := objGet(browser, "attachment")
	parts := []string{fmt.Sprintf("attach OK %dms", response.ElapsedMs)}
	if replaced, ok := objGet(data, "replaced").(bool); ok {
		parts = append(parts, fmt.Sprintf("replaced=%t", replaced))
	}
	if id := objStr(data, "id"); id != "" {
		parts = append(parts, "id="+id)
	}
	if mode := firstNonEmpty(objStr(browser, "mode"), objStr(data, "mode")); mode != "" {
		parts = append(parts, "mode="+mode)
	}
	if targetID := firstNonEmpty(objStr(browser, "targetId"), objStr(attachment, "targetId")); targetID != "" {
		parts = append(parts, "target="+targetID)
	}
	if targetType := objStr(browser, "targetType"); targetType != "" && targetType != "page" {
		parts = append(parts, "type="+targetType)
	}
	if title := firstNonEmpty(objStr(page, "title"), objStr(browser, "title")); title != "" {
		parts = append(parts, "title="+clipStr(title, 50))
	}
	if url := firstNonEmpty(objStr(page, "currentUrl"), objStr(browser, "url"), objStr(attachment, "attachedUrl")); url != "" {
		parts = append(parts, "url="+url)
	}
	return strings.Join(parts, " ")
}

// formatTargetsText renders `dsb targets` concisely in plain text.
func formatTargetsText(response *Response, compact bool) string {
	if !response.Ok() {
		if compact {
			return formatCompactAttachOrTargetsFailure("targets", response)
		}
		return formatFailWithHint("targets", response, true)
	}
	data := response.Data()
	targets := asArray(objGet(data, "targets"))
	mode := objStr(data, "mode")
	if compact {
		head := fmt.Sprintf("targets OK %dms", response.ElapsedMs)
		if mode != "" {
			head += " mode=" + mode
		}
		return head + compactTargets(data)
	}
	var b strings.Builder
	head := fmt.Sprintf("targets OK %dms", response.ElapsedMs)
	if mode != "" {
		head += " mode=" + mode
	}
	head += fmt.Sprintf(" count=%d", len(targets))
	b.WriteString(head + "\n")
	for _, target := range targets {
		tid := objStr(target, "targetId")
		ttype := objStr(target, "type")
		title := objStr(target, "title")
		url := objStr(target, "url")
		b.WriteString(fmt.Sprintf("  %s  %s  %s  %s\n", tid, ttype, title, url))
	}
	return strings.TrimRight(b.String(), "\n")
}

func formatCompactAttachOrTargetsFailure(label string, response *Response) string {
	head := fmt.Sprintf("%s FAIL %dms", label, response.ElapsedMs)
	detail := summarize(response.Data())
	detail += compactTargets(response.Data())
	if response.Msg() != "" {
		detail = " msg=" + compactText(response.Msg(), 400) + detail
	}
	for _, key := range []string{"hint", "execution"} {
		if value := objGet(response.Data(), key); value != nil {
			detail += " " + key + "=" + formatCompactInline(value, 300)
		}
	}
	return head + detail
}

// formatFailHeader builds a single-line failure header.
func formatFailHeader(label string, response *Response) string {
	head := fmt.Sprintf("%s FAIL %dms", label, response.ElapsedMs)
	if response.Msg() != "" {
		head += " msg=" + compactText(response.Msg(), 400)
	}
	return head
}

// formatFailWithHint builds a concise multi-line failure text with hint and optional candidate targets.
func formatFailWithHint(label string, response *Response, includeTargets bool) string {
	var b strings.Builder
	b.WriteString(formatFailHeader(label, response) + "\n")
	data := response.Data()
	if hint := objStr(data, "hint"); hint != "" {
		b.WriteString("hint: " + hint + "\n")
	}
	if status := firstNonEmpty(objStr(data, "actionStatus"), objStr(objGet(data, "execution"), "actionStatus")); status != "" && status != "not-started" {
		b.WriteString("actionStatus: " + status + "\n")
	}
	if cmdID := objStr(objGet(data, "execution"), "commandId"); cmdID != "" {
		b.WriteString("commandId: " + cmdID + "\n")
	}
	if includeTargets {
		if targets := asArray(objGet(data, "targets")); len(targets) > 0 {
			b.WriteString(fmt.Sprintf("targets (%d):\n", len(targets)))
			for _, target := range targets {
				b.WriteString(fmt.Sprintf("  %s  %s  %s  %s\n",
					objStr(target, "targetId"), objStr(target, "type"), objStr(target, "title"), objStr(target, "url")))
			}
		}
	}
	return strings.TrimRight(b.String(), "\n")
}

// formatBatchText renders a batch/job response in concise plain text without raw JSON envelopes.
func formatBatchText(response *Response, label string) string {
	return formatBatchTextWithLimit(response, label, defaultTextOutputLimit, 1200)
}

// formatBatchTextWithLimit renders a batch/job response in plain text with configurable truncation limits (0 = unlimited).
func formatBatchTextWithLimit(response *Response, label string, maxTotalChars int, maxStepChars int) string {
	verdict := "FAIL"
	if response.Ok() {
		verdict = "OK"
	}
	var b strings.Builder
	head := fmt.Sprintf("%s %s %dms", label, verdict, response.ElapsedMs)
	detail := summarize(response.Data())
	if !response.Ok() && response.Msg() != "" {
		detail = " msg=" + compactText(response.Msg(), 400) + detail
	}
	b.WriteString(head + detail + "\n")

	results := asArray(objGet(response.Data(), "results"))
	if results == nil {
		// Async job wraps results under data.data.results
		results = asArray(objGet(objGet(response.Data(), "data"), "results"))
	}
	for _, step := range results {
		stepObj := asObj(step)
		if stepObj == nil {
			continue
		}
		idx := pyStr(mustGet(stepObj, "index"))
		cmd := objStr(stepObj, "command")
		stepOK, _ := objGet(stepObj, "ok").(bool)
		mark := "OK"
		if !stepOK {
			mark = "FAIL"
		}
		stepData := objGet(stepObj, "data")
		line := fmt.Sprintf("  [%s] %s %s", idx, cmd, mark)
		if stepSummary := summarize(stepData); stepSummary != "" {
			line += stepSummary
		}
		if !stepOK {
			if msg := objStr(stepObj, "msg"); msg != "" {
				line += " msg=" + compactText(msg, 300)
			}
		}
		b.WriteString(line + "\n")
		if expect := objGet(stepObj, "expectResult"); expect != nil {
			b.WriteString("      expect: " + formatCompactInline(expect, 300) + "\n")
		}
		if readback := objGet(stepObj, "readback"); readback != nil {
			b.WriteString("      readback: " + formatCompactInline(readback, 300) + "\n")
		}
		if pruned := pruneRedundantData(stepData, stepOK, true); pruned != nil {
			// Show remaining non-scalar payload (e.g., execute_js result or state text) concisely
			rendered := formatTextValue(pruned, 3, maxStepChars)
			if rendered != "" {
				b.WriteString(rendered + "\n")
			}
		}
	}
	text := strings.TrimRight(b.String(), "\n")
	if maxTotalChars > 0 {
		runes := []rune(text)
		if len(runes) > maxTotalChars {
			return string(runes[:maxTotalChars]) + "\n...(truncated; use --index/--select/--out or dsb last)"
		}
	}
	return text
}

// formatSideOutputText renders a response or payload as untruncated plain text for --out / --grep.
func formatSideOutputText(value Value) string {
	obj := asObj(value)
	if obj != nil {
		if _, hasOK := obj.Get("ok"); hasOK {
			resp := &Response{Envelope: value}
			if asArray(objGet(resp.Data(), "results")) != nil ||
				asArray(objGet(objGet(resp.Data(), "data"), "results")) != nil {
				return formatBatchTextWithLimit(resp, "commands", 0, 0)
			}
			var b strings.Builder
			verdict := "FAIL"
			if resp.Ok() {
				verdict = "OK"
			}
			head := verdict + summarize(resp.Data())
			if !resp.Ok() && resp.Msg() != "" {
				head += " msg=" + compactText(resp.Msg(), 400)
			}
			b.WriteString(head + "\n")
			if pruned := pruneRedundantData(resp.Data(), resp.Ok(), false); pruned != nil {
				if rendered := formatTextValue(pruned, 0, 0); rendered != "" {
					b.WriteString(rendered + "\n")
				}
			}
			return strings.TrimRight(b.String(), "\n")
		}
	}
	return formatTextValue(value, 0, 0)
}

// formatReportText renders `dsb report` as concise plain text.
func formatReportText(report Value) string {
	var b strings.Builder
	counts := objGet(report, "counts")
	b.WriteString(fmt.Sprintf("report dir=%s success=%s failure=%s skipped=%s unknown=%s\n",
		objStr(report, "recordDirectory"),
		pyStr(objGet(counts, "success")),
		pyStr(objGet(counts, "failure")),
		pyStr(objGet(counts, "skipped")),
		pyStr(objGet(counts, "unknown"))))
	for i, step := range asArray(objGet(report, "steps")) {
		line := fmt.Sprintf("  %d. %s %s", i+1, objStr(step, "method"), objStr(step, "status"))
		if action := objStr(step, "actionStatus"); action != "" {
			line += " action=" + action
		}
		if code := objStr(step, "errorCode"); code != "" {
			line += " errorCode=" + code
		}
		if resp := objStr(step, "response"); resp != "" {
			line += " evidence=" + resp
		}
		b.WriteString(line + "\n")
		for j, child := range asArray(objGet(step, "children")) {
			cline := fmt.Sprintf("     %d.%d %s %s", i+1, j+1, objStr(child, "method"), objStr(child, "status"))
			if action := objStr(child, "actionStatus"); action != "" {
				cline += " action=" + action
			}
			b.WriteString(cline + "\n")
		}
	}
	return strings.TrimRight(b.String(), "\n")
}

// formatHistoryText renders `dsb history` as concise plain-text lines.
func formatHistoryText(recordDir string, summary []map[string]any) string {
	var b strings.Builder
	b.WriteString(fmt.Sprintf("history (%d) dir=%s\n", len(summary), recordDir))
	for _, item := range summary {
		okStr := "FAIL"
		if ok, _ := item["ok"].(bool); ok {
			okStr = "OK"
		}
		idx, _ := item["index"].(int)
		method, _ := item["method"].(string)
		elapsed, _ := item["elapsedMs"].(int)
		msg, _ := item["msg"].(string)
		line := fmt.Sprintf("  #%03d %s %s %dms", idx, method, okStr, elapsed)
		if msg != "" && msg != "null" {
			line += " " + msg
		}
		b.WriteString(line + "\n")
	}
	return strings.TrimRight(b.String(), "\n")
}

// formatUploadsText renders `dsb uploads` as concise plain-text lines.
func formatUploadsText(response *Response) string {
	if !response.Ok() {
		return formatFailHeader("uploads", response)
	}
	files := asArray(objGet(response.Data(), "files"))
	if len(files) == 0 {
		return "uploads: 0"
	}
	var b strings.Builder
	b.WriteString(fmt.Sprintf("uploads: %d\n", len(files)))
	for _, f := range files {
		b.WriteString("  " + formatCompactInline(f, 200) + "\n")
	}
	return strings.TrimRight(b.String(), "\n")
}


