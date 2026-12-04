package main

// 各子命令的实现。退出码:0 成功 / 1 传输或协议错 / 2 业务失败 / 3 用法错。

import (
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

// cmdHealth 健康检查。
func cmdHealth(client CommandAPI, args *Args, out *Printer) (int, error) {
	response, err := client.Health()
	if err != nil {
		return 0, err
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if handled {
		return verdict(response), nil
	}
	if out.Mode == "json" {
		out.JSON(value)
	} else {
		out.printLine(formatHealthText(response))
	}
	return verdict(response), nil
}

// cmdMethods 命令清单。
func cmdMethods(client CommandAPI, args *Args, out *Printer) (int, error) {
	response, err := client.Methods()
	if err != nil {
		return 0, err
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if handled {
		return verdict(response), nil
	}
	if out.Select != nil || len(out.Fields) > 0 {
		out.JSON(value)
		return verdict(response), nil
	}
	if !response.Ok() {
		out.JSON(response.Envelope)
		return ExitBusiness, nil
	}
	names := []string{}
	for _, item := range asArray(objGet(response.Data(), "methods")) {
		if text, ok := item.(string); ok {
			names = append(names, text)
		}
	}
	if args.Filter != nil && *args.Filter != "" {
		lowered := strings.ToLower(*args.Filter)
		filtered := make([]string, 0, len(names))
		for _, name := range names {
			if strings.Contains(strings.ToLower(name), lowered) {
				filtered = append(filtered, name)
			}
		}
		names = filtered
	}
	if out.Mode == "json" {
		out.JSON(ObjOf("count", numberFromInt(len(names)), "methods", stringsToValues(names)))
	} else if args.Compact {
		fmt.Fprintln(out.Out, strings.Join(names, " "))
	} else {
		filter := "无"
		if args.Filter != nil && *args.Filter != "" {
			filter = *args.Filter
		}
		out.Line(fmt.Sprintf("共 %d 个方法(过滤条件:%s)", len(names), filter))
		for _, name := range names {
			fmt.Fprintln(out.Out, "  "+name)
		}
	}
	return ExitOK, nil
}

// cmdConfig 服务端生效配置。
func cmdConfig(client CommandAPI, args *Args, out *Printer) (int, error) {
	response, err := client.Config()
	if err != nil {
		return 0, err
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if !handled {
		if out.Mode == "json" {
			out.JSON(value)
		} else {
			out.Response(response, "config", false, 0, false, nil)
		}
	}
	return verdict(response), nil
}

// cmdTasks 当前活着的任务。
func cmdTasks(client CommandAPI, args *Args, out *Printer) (int, error) {
	response, err := client.Tasks()
	if err != nil {
		return 0, err
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if !handled {
		if out.Mode == "json" {
			out.JSON(value)
		} else {
			out.printLine(formatTasksText(response))
		}
	}
	return verdict(response), nil
}

// cmdRecipes 列配方 / 跑配方(显式点名才跑)。
func cmdRecipes(client CommandAPI, args *Args, out *Printer) (int, error) {
	if args.Run != nil {
		params := NewObj()
		params.Set("name", *args.Run)
		variables, err := parseKV(args.Var)
		if err != nil {
			return 0, err
		}
		if variables.Len() > 0 {
			params.Set("vars", variables)
		}
		response, err := client.Command("run_recipe", params, nil, 0, "run_recipe("+*args.Run+")")
		if err != nil {
			return 0, err
		}
		out.Response(response, "run_recipe("+*args.Run+")", false, 0, false, nil)
		return verdict(response), nil
	}
	response, err := client.Command("list_recipes", NewObj(), nil, 0, "list_recipes")
	if err != nil {
		return 0, err
	}
	value, err := pickIndex(response.Envelope, indexValue(args), args.Index != nil)
	if err != nil {
		return 0, err
	}
	if out.Mode == "json" || !response.Ok() {
		out.JSON(value)
		return verdict(response), nil
	}
	data := asObj(response.Data())
	directory, count := "", Value(nil)
	if data != nil {
		directory = objStr(data, "dir")
		count = mustGet(data, "count")
	}
	out.Line(fmt.Sprintf("配方目录:%s(共 %s 个)", directory, pyStr(count)))
	for _, item := range asArray(objGet(data, "recipes")) {
		out.Line(fmt.Sprintf("  %s  步数=%s  %s", objStr(item, "name"), pyStr(objGet(item, "stepCount")),
			objStr(item, "description")))
	}
	return ExitOK, nil
}

// cmdStart 起一个任务。
func cmdStart(client CommandAPI, args *Args, out *Printer) (int, error) {
	browser := derefOr(args.Browser, "")
	response, err := startWithProfile(client, args, browser)
	if err != nil {
		return 0, err
	}
	if response.Ok() {
		if honored, ok := objBool(response.Data(), "engineHonored"); ok && !honored {
			out.Warn("注意:engineHonored=false —— 这个服务实例没有按 browser 参数切浏览器(常见于旧发布包)")
		}
	}
	// --index 投影出来的 value 在这里用不上(打印的是整封回执),所以第一个返回值丢掉
	_, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if handled {
		return verdict(response), nil
	}
	out.Response(response, "start", false, 0, false, nil)
	return verdict(response), nil
}

// cmdClose 关掉这个任务。
func cmdClose(client CommandAPI, args *Args, out *Printer) (int, error) {
	var response *Response
	var err error
	if args.CloseBrowser {
		response, err = client.Command("close", ObjOf("closeBrowser", true), nil, 0, "close")
	} else {
		response, err = client.Close(nil)
	}
	if err != nil {
		return 0, err
	}
	// 同 cmdStart:这里打印的是整封回执,投影出来的 value 用不上
	if concrete, ok := client.(*Client); ok {
		cleanupAndroidForwardForTask(concrete.TaskID)
	}
	_, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if !handled {
		out.Response(response, "close", false, 0, false, nil)
	}
	return verdict(response), nil
}

// cmdShutdown 关掉所有任务与共享浏览器。
func cmdShutdown(client CommandAPI, args *Args, out *Printer) (int, error) {
	response, err := client.Shutdown()
	if err != nil {
		return 0, err
	}
	cleanupAllAndroidForwards()
	out.Response(response, "shutdown", false, 0, false, nil)
	return verdict(response), nil
}

// cmdRun 执行一条命令。
func cmdRun(client CommandAPI, args *Args, out *Printer) (int, error) {
	stdinSources := 0
	for _, source := range []*string{args.Params, args.Expect, args.Readback, args.Precondition} {
		if source != nil && *source == "-" {
			stdinSources++
		}
	}
	if stdinSources > 1 {
		return 0, usageErrorf("stdin can supply only one of --params, --expect, or --readback; use files for the others")
	}
	params, err := loadPayload(args.Params, args.Param)
	if err != nil {
		return 0, err
	}
	// 动作类命令服务端默认一次都不重发(可能已经生效),但伪故障里有很大一支是「命令还没发出去就撞上了
	// 噪声」——那种情况重发是无害的,而这一次到底是不是写操作只有调用方知道。所以给 run 也开一个
	// --retry-on-spurious。
	if args.RetrySpur {
		params.Set("retryOnSpurious", true)
	}
	if args.Precondition != nil {
		prerequisite, err := loadPayload(args.Precondition, nil)
		if err != nil {
			return 0, err
		}
		if objStr(prerequisite, "js") == "" {
			return 0, usageErrorf("--precondition requires js")
		}
		params.Set("precondition", prerequisite)
	}
	if args.Expect != nil {
		expectation, err := loadPayload(args.Expect, nil)
		if err != nil {
			return 0, err
		}
		if objStr(expectation, "js") == "" {
			return 0, usageErrorf("--expect requires js")
		}
		params.Set("expect", expectation)
	}
	if args.Readback != nil {
		script, err := readTextSource(*args.Readback)
		if err != nil {
			return 0, err
		}
		params.Set("readback", script)
	}
	if args.CommandTimeoutMs != nil {
		ms, err := strconv.Atoi(*args.CommandTimeoutMs)
		if err != nil || ms < 1 || ms > 900000 {
			return 0, usageErrorf("--command-timeout-ms must be 1..900000")
		}
		params.Set("commandTimeoutMs", numberFromInt(ms))
	}
	if args.Sensitive {
		params.Set("sensitive", true)
	}
	if args.ExpectPopup {
		params.Set("expectPopup", true)
	}
	if args.PopupTimeoutMs != nil {
		if *args.PopupTimeoutMs < 0 || *args.PopupTimeoutMs > 120000 {
			return 0, usageErrorf("--popup-timeout-ms must be 0..120000")
		}
		params.Set("popupTimeoutMs", numberFromInt(*args.PopupTimeoutMs))
	}

	method := "run"
	if args.Method != nil {
		method = *args.Method
	}
	if args.WaitUntil != nil {
		if method != "go_to_url" && method != "navigate" {
			return 0, usageErrorf("--wait-until is only supported by go_to_url and navigate")
		}
		switch *args.WaitUntil {
		case "commit", "domcontentloaded", "load", "networkidle":
			params.Set("waitUntil", *args.WaitUntil)
		default:
			return 0, usageErrorf("invalid --wait-until: %s", *args.WaitUntil)
		}
	}
	// 常见别名容错: press_key -> send_keys(key 与 keys 二选一,统一成 keys 后再发,
	// 并把 key 从参数里摘掉,避免服务端回 unknownParams:["key"] 的噪音)
	label := method
	if method == "press_key" {
		method = "send_keys"
		if val, ok := params.Get("key"); ok {
			params.Set("keys", val)
			params.Delete("key")
		}
	}
	// 别名容错:get_screenshot -> screenshot(服务端只认 screenshot,实测每次都敲错);
	// execute_js 的参数名 script -> body(服务端只认 body|bodyFile,常见误敲是 script=)
	if method == "get_screenshot" {
		method = "screenshot"
	}
	if method == "execute_js" {
		if val, ok := params.Get("script"); ok {
			params.Set("body", val)
			params.Delete("script")
		}
	}
	response, err := client.Command(method, params, nil, 0, "")
	if err != nil {
		return 0, err
	}
	hasPayload := false
	var payload Value
	if args.Index != nil {
		picked, pickErr := pickIndex(response.Envelope, *args.Index, true)
		if pickErr != nil {
			return 0, pickErr
		}
		payload = picked
		hasPayload = true
	}
	value := response.Envelope
	if hasPayload {
		value = payload
	}
	handled, err := emitSideOutput(out, args, value)
	if err != nil {
		return 0, err
	}
	if !handled {
		out.Response(response, label, false, 0, hasPayload, payload)
	}
	return verdict(response), nil
}

// cmdBatch 批量执行命令(数组 JSON,默认读标准输入)。
func cmdBatch(client CommandAPI, args *Args, out *Printer) (int, error) {
	text, err := readBatchSource(args.File)
	if err != nil {
		return 0, err
	}
	parsed, err := DecodeJSON(text)
	if err != nil {
		return 0, usageErrorf("批量命令不是合法 JSON:%v", err)
	}
	commands := asArray(unwrapCommands(parsed))
	if commands == nil {
		return 0, usageErrorf("批量命令必须是数组,例如 [{\"get_title\":{}},{\"get_url\":{}}]" +
			"(也接受 {\"commands\":[…]},或整个请求体 {\"method\":\"commands\",\"params\":{…}})")
	}
	maxDuration := 0
	if args.MaxDurationMs != nil {
		maxDuration = *args.MaxDurationMs
	}
	response, err := client.Batch(commands, !args.KeepGoing, args.StopExpect, args.AsyncMode,
		maxDuration, 0, nil)
	if err != nil {
		return 0, err
	}
	if args.AsyncMode {
		if !response.Ok() || !args.Wait {
			return emitCommandResult(response, args, out, "commands(async)")
		}
		jobID := objStr(response.Data(), "jobId")
		if jobID == "" {
			out.Warn("服务端没有返回 jobId,无法等待")
			return ExitBusiness, nil
		}
		return waitAndReport(client, args, out, jobID, pollValue(args), waitTimeoutValue(args))
	}
	return emitCommandResult(response, args, out, "commands")
}

// waitAndReport 轮询异步任务并汇报进度(每步一行,方便盯长批次)。
func waitAndReport(client CommandAPI, args *Args, out *Printer, jobID string, poll, timeout float64) (int, error) {
	seen := 0
	tick := func(response *Response) {
		data := asObj(response.Data())
		if data == nil {
			return
		}
		steps := 0
		if number, ok := data.Get("steps"); ok {
			if parsed, err := strconv.Atoi(pyStr(number)); err == nil {
				steps = parsed
			}
		}
		if steps > seen {
			seen = steps
			out.Warn(fmt.Sprintf("  任务 %s:已跑 %d 步(状态 %s)", jobID, steps, pyStr(mustGet(data, "status"))))
		}
	}
	final, err := client.WaitJob(jobID, poll, timeout, tick)
	if err != nil {
		if transport, ok := asTransport(err); ok {
			out.Warn(transport.Message)
			return ExitTransport, nil
		}
		return 0, err
	}
	data := asObj(final.Data())
	status := ""
	if data != nil {
		status = objStr(data, "status")
	}
	result := asObj(objGet(data, "data"))
	out.Warn(fmt.Sprintf("任务 %s 结束:状态=%s 成功=%s 失败=%s 断言未过=%s 耗时=%sms", jobID, status,
		pyStr(objGet(result, "succeeded")), pyStr(objGet(result, "failed")),
		pyStr(objGet(result, "expectFailed")), pyStr(objGet(data, "durationMs"))))
	if final.Msg() != "" {
		out.Warn("  原因:" + final.Msg())
	}
	if data != nil {
		if errorValue, ok := data.Get("error"); ok && !isEmptyJSON(errorValue) {
			out.Warn("  错误:" + pyStr(errorValue))
		}
	}
	code, outputErr := emitCommandResult(final, args, out, "job")
	if outputErr != nil && status != "done" {
		return ExitBusiness, nil
	}
	if status != "done" && code == ExitOK {
		code = ExitBusiness
	}
	return code, outputErr
}

// cmdJob 查/等异步任务。
func cmdJob(client CommandAPI, args *Args, out *Printer) (int, error) {
	jobID := derefOr(args.JobID, "")
	if args.Wait {
		return waitAndReport(client, args, out, jobID, pollValue(args), waitTimeoutValue(args))
	}
	response, err := client.Job(jobID, true)
	if err != nil {
		return 0, err
	}
	return emitCommandResult(response, args, out, "job")
}

// cmdUpload 把文件送到服务端暂存区。
func cmdUpload(client CommandAPI, args *Args, out *Printer) (int, error) {
	path := derefOr(args.File, "")
	filename := derefOr(args.Filename, "")
	response, err := client.Upload(path, filename)
	if err != nil {
		return 0, err
	}
	label := filename
	if label == "" {
		label = filepath.Base(path)
	}
	out.Response(response, "upload("+label+")", false, 0, false, nil)
	return verdict(response), nil
}

// cmdUploads 列出暂存文件;--delete 删一个。
func cmdUploads(client CommandAPI, args *Args, out *Printer) (int, error) {
	if args.Delete != nil {
		response, err := client.DeleteUpload(*args.Delete)
		if err != nil {
			return 0, err
		}
		out.Response(response, "delete_upload("+*args.Delete+")", false, 0, false, nil)
		return verdict(response), nil
	}
	response, err := client.Uploads()
	if err != nil {
		return 0, err
	}
	value, err := pickIndex(response.Envelope, indexValue(args), args.Index != nil)
	if err != nil {
		return 0, err
	}
	if out.Mode == "json" {
		out.JSON(value)
	} else {
		out.printLine(formatUploadsText(response))
	}
	return verdict(response), nil
}

// warnObservation 把取证告警留在 stderr(即使 stdout 只要文本或投影后的 JSON)。
func warnObservation(out *Printer, data Value) {
	object := asObj(data)
	if object == nil {
		return
	}
	degraded, _ := objGet(data, "capture_degraded").(bool)
	_, hasShotError := object.Get("screenshot_error")
	if degraded || hasShotError {
		note, _ := object.Get("capture_note")
		if note == nil {
			note, _ = object.Get("screenshot_error")
		}
		out.Warn("截图取证不完整:" + pyStr(note))
	}
	if flag, ok := object.Get("snapshotConsistent"); ok {
		if consistent, isBool := flag.(bool); isBool && !consistent {
			issues, exists := object.Get("snapshotIssues")
			if !exists {
				issues, _ = object.Get("snapshotHint")
			}
			out.Warn("快照不可靠:" + pyStr(issues))
		}
	}
	for _, field := range []string{"observationComplete", "probeTrustworthy", "indicesUsable"} {
		if flag, ok := object.Get(field); ok {
			if value, isBool := flag.(bool); isBool && !value {
				out.Warn(field + "=false，不能据此确认操作结果或继续使用旧索引")
			}
		}
	}
	if status, ok := object.Get("actionStatus"); ok && status == "unknown" {
		out.Warn("动作结果未知，请先读取业务结果，勿自动重试")
	}
}

// cmdState 页面状态摘要:标题、URL、元素数,以及可选的元素清单/正文。
func cmdState(client CommandAPI, args *Args, out *Printer) (int, error) {
	params := NewObj()
	params.Set("highlight", args.Highlight)
	params.Set("screenshot", args.Screenshot)
	params.Set("includeElements", !args.TextOnly)
	if args.ViewportExpansion != nil {
		params.Set("viewportExpansion", numberFromInt(*args.ViewportExpansion))
	}
	if args.IncludeFrames {
		params.Set("includeFrames", true)
	}
	if args.MaxElements != nil {
		params.Set("maxElements", numberFromInt(*args.MaxElements))
	}
	response, err := client.Command("get_browser_state", params, nil, 0, "get_browser_state")
	if err != nil {
		return 0, err
	}
	warnObservation(out, response.Data())
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if handled {
		return verdict(response), nil
	}
	if out.Select != nil || len(out.Fields) > 0 || !response.Ok() {
		out.JSON(value)
		return verdict(response), nil
	}
	data := asObj(response.Data())
	if args.TextOnly {
		out.Line(objStr(data, "text"))
		return ExitOK, nil
	}
	elements := asArray(objGet(data, "elements"))
	truncated := ""
	if flag, ok := objGet(data, "elementsTruncated").(bool); ok && flag {
		truncated = ",已截断"
	}
	out.Line("标题:" + objStr(data, "title"))
	out.Line("URL:" + objStr(data, "url"))
	out.Line(fmt.Sprintf("元素:%s 个(内联 %d%s)  截图:%s", pyStr(mustGet(data, "elementCount")),
		len(elements), truncated, objStr(data, "screenshot")))
	tabs := asArray(objGet(data, "tabs"))
	if len(tabs) > 1 {
		parts := make([]string, 0, len(tabs))
		for _, tab := range tabs {
			parts = append(parts, fmt.Sprintf("[%s]%s", pyStr(objGet(tab, "index")), objStr(tab, "title")))
		}
		out.Line(fmt.Sprintf("页签 %d 个:%s", len(tabs), strings.Join(parts, " / ")))
	}
	if args.Full {
		for _, element := range elements {
			value := objStr(element, "value")
			extra := ""
			if value != "" {
				extra = " value=" + value
			}
			out.Line(fmt.Sprintf("  [%s] <%s> %s%s", pyStr(objGet(element, "index")),
				objStr(element, "tag"), objStr(element, "text"), extra))
		}
		if text := objStr(data, "text"); text != "" {
			out.Line("---- 可交互结构化文本 ----")
			out.Line(text)
		}
	}
	return ExitOK, nil
}

// cmdJS 执行 JavaScript。
func cmdJS(client CommandAPI, args *Args, out *Printer) (int, error) {
	body := ""
	if args.Script != nil {
		read, err := readTextSource(*args.Script)
		if err != nil {
			return 0, err
		}
		body = read
	}
	params := NewObj()
	params.Set("body", body)
	variables, err := parseKV(args.Var)
	if err != nil {
		return 0, err
	}
	if variables.Len() > 0 {
		params.Set("vars", variables)
	}
	// 只读脚本在「Object doesn't exist」这类 Playwright 事件分发伪故障下重发是无害的,而 execute_js
	// 恰恰是最常用的只读命令。不给这个开关时,调用方只能自己手拼 {"body":…,"retryOnSpurious":true}
	// 的 JSON 走 --params,把「用 dsb 少踩坑」这件事又还回去了。
	if args.RetrySpur {
		params.Set("retryOnSpurious", true)
	}
	response, err := client.Command("execute_js", params, nil, 0, "execute_js")
	if err != nil {
		return 0, err
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if handled {
		return verdict(response), nil
	}
	// A script that produced no value succeeds with data.result left out of the envelope (null
	// fields are not serialized). That is a null result, not a missed selection.
	if out.Select != nil && *out.Select == "data.result" && len(out.Fields) == 0 && response.Ok() &&
		objGet(response.Data(), "result") == nil {
		if hint := objStr(response.Data(), "hint"); hint != "" {
			out.Warn(hint)
		}
		out.printLine("null")
		return ExitOK, nil
	}
	if out.Mode == "json" || out.Select != nil {
		out.JSON(value)
	} else if response.Ok() {
		result := objGet(response.Data(), "result")
		if result == nil {
			if hint := objStr(response.Data(), "hint"); hint != "" {
				out.Warn(hint)
			}
		}
		// JS 的「值」才是重点:默认直接输出简洁纯文本值(去掉信封/元数据噪音);--summary 走单行摘要
		out.Response(response, "execute_js", false, 0, true, result)
	} else {
		out.Response(response, "execute_js", false, 0, false, nil)
	}
	return verdict(response), nil
}

// recordIndexPattern 从记录文件名(000001.res.json 这种)里抠出序号。
var recordIndexPattern = regexp.MustCompile("^([0-9]+)")

// cmdLast 重放本会话最近一次的响应(与 PowerShell 客户端的 -Last 一致)。
func cmdLast(client *Client, args *Args, out *Printer) (int, error) {
	entries, err := os.ReadDir(client.RecordDir)
	if err != nil {
		return 0, usageErrorf("还没有任何记录:%s", client.RecordDir)
	}
	files := []string{}
	for _, entry := range entries {
		if !entry.IsDir() && strings.HasSuffix(entry.Name(), ".res.json") {
			if args.ID != nil && !recordBelongsToTask(client.RecordDir, entry.Name(), client.TaskID) {
				continue
			}
			files = append(files, entry.Name())
		}
	}
	if len(files) == 0 {
		if args.ID != nil {
			return 0, usageErrorf("No recorded response with a valid request for task %d in %s; missing or invalid request records cannot establish task ownership", client.TaskID, client.RecordDir)
		}
		return 0, usageErrorf("还没有任何记录:%s", client.RecordDir)
	}
	// 记录文件名是 %03d.res.json,而 %03d 只是「最小宽度」:第 1000 条叫 1000.res.json,
	// 字典序排在 999.res.json **前面**。所以不能 sort.Strings 之后取最后一个 ——
	// 一个会话里记录超过 999 条以后,dsb last 会一直重放第 999 条,而且退出码是 0,
	// 从外面完全看不出来。这里按数字前缀取最大。
	latest, index := "", -1
	for _, name := range files {
		current := -1
		if match := recordIndexPattern.FindStringSubmatch(name); match != nil {
			current, _ = strconv.Atoi(match[1])
		}
		if current > index {
			latest, index = name, current
		}
	}
	if index < 0 {
		// 一个数字前缀都没有:退回字典序取最后一个(正常不会走到,但别在这里崩)
		sort.Strings(files)
		latest, index = files[len(files)-1], 0
	}
	text, readErr := readLocalFile(filepath.Join(client.RecordDir, latest))
	if readErr != nil {
		return 0, readErr
	}
	envelope, parseErr := DecodeJSON(text)
	if parseErr != nil {
		return 0, usageErrorf("最近一份记录不是合法 JSON:%v", parseErr)
	}
	if flag, ok := objGet(envelope, "sendFailed").(bool); ok && flag {
		out.Warn(fmt.Sprintf("#%03d 这次是发送失败:%s", index, pyStr(objGet(envelope, "error"))))
		return ExitTransport, nil
	}
	value, err := pickIndex(envelope, indexValue(args), args.Index != nil)
	if err != nil {
		return 0, err
	}
	if out.Mode == "json" {
		out.JSON(value)
	} else {
		out.Response(&Response{Envelope: envelope}, "last", index > 0, index, args.Index != nil, value)
	}
	return ExitOK, nil
}

// cmdHistory 按方法名回查最近的请求/响应记录
//
// 以前找某次点击的回执只能翻 logs/agent/<会话>/ 下的编号文件(4034 恰好是 list_profiles
// 不是点击),steps.log 还是 grep 需要 -a 的二进制格式。这里直接扫 .req.json 按方法过滤,
// 每条给出序号、方法、ok、错误摘要、耗时,--json 输出完整信封,--index 选第几条。
func cmdHistory(client *Client, args *Args, out *Printer) (int, error) {
	entries, err := os.ReadDir(client.RecordDir)
	if err != nil {
		return 0, usageErrorf("还没有任何记录:%s", client.RecordDir)
	}
	method := ""
	if args.Method != nil {
		method = *args.Method
	}
	limit := 10
	if args.Limit != nil && *args.Limit > 0 {
		limit = *args.Limit
	}
	type record struct {
		index     int
		res       string
		req       string
		method    string
		ok        bool
		summary   string
		elapsedMs int
	}
	// 序号倒着收集(最新的在前),按方法过滤,取前 limit 条
	type hit struct {
		index int
		res   string
	}
	hits := []hit{}
	for _, entry := range entries {
		if entry.IsDir() || !strings.HasSuffix(entry.Name(), ".res.json") {
			continue
		}
		idx := -1
		if match := recordIndexPattern.FindStringSubmatch(entry.Name()); match != nil {
			idx, _ = strconv.Atoi(match[1])
		}
		if idx < 0 {
			continue
		}
		if args.ID != nil && !recordBelongsToTask(client.RecordDir, entry.Name(), client.TaskID) {
			continue
		}
		hits = append(hits, hit{index: idx, res: entry.Name()})
	}
	// 序号降序:最新在前
	sort.Slice(hits, func(i, j int) bool { return hits[i].index > hits[j].index })
	summary := []map[string]any{}
	for _, h := range hits {
		if len(summary) >= limit {
			break
		}
		text, readErr := readLocalFile(filepath.Join(client.RecordDir, h.res))
		if readErr != nil {
			continue
		}
		envelope, parseErr := DecodeJSON(text)
		if parseErr != nil {
			continue
		}
		reqText, reqErr := readLocalFile(filepath.Join(client.RecordDir, strings.TrimSuffix(h.res, ".res.json")+".req.json"))
		if reqErr != nil {
			continue
		}
		reqEnvelope, reqParseErr := DecodeJSON(reqText)
		if reqParseErr != nil {
			continue
		}
		reqMethod := ""
		if value, ok := objGet(reqEnvelope, "method").(string); ok {
			reqMethod = value
		}
		if method != "" && !strings.EqualFold(reqMethod, method) {
			continue
		}
		summary = append(summary, map[string]any{
			"index":     h.index,
			"method":    reqMethod,
			"ok":        objGetBool(envelope, "ok"),
			"msg":       clipStr(pyStr(objGet(envelope, "msg")), 120),
			"elapsedMs": objGetInt(envelope, "data.execution.elapsedMs"),
		})
	}
	if len(summary) == 0 {
		if method != "" {
			return 0, usageErrorf("最近 %d 条记录里没有方法为 %s 的条目(%s)", limit, method, client.RecordDir)
		}
		return 0, usageErrorf("还没有任何记录:%s", client.RecordDir)
	}
	if args.Index != nil && *args.Index >= 0 && *args.Index < len(summary) {
		// --index 选中的条目直接重放完整响应(与 last 的行为一致)
		picked := summary[*args.Index]
		idx, _ := picked["index"].(int)
		name := fmt.Sprintf("%03d.res.json", idx)
		text, readErr := readLocalFile(filepath.Join(client.RecordDir, name))
		if readErr != nil {
			return 0, readErr
		}
		envelope, parseErr := DecodeJSON(text)
		if parseErr != nil {
			return 0, usageErrorf("记录 #%03d 不是合法 JSON:%v", idx, parseErr)
		}
		out.JSON(envelope)
		return ExitOK, nil
	}
	if out.Mode == "json" {
		out.JSON(map[string]any{"recordDir": client.RecordDir, "count": len(summary), "records": summary})
	} else {
		out.printLine(formatHistoryText(client.RecordDir, summary))
	}
	return ExitOK, nil
}

// objGetBool 按点分路径读布尔值(读不到返回 false)。
func objGetBool(envelope Value, path string) bool {
	value := objGetPath(envelope, path)
	flag, _ := value.(bool)
	return flag
}

// objGetInt 按点分路径读整数(读不到返回 0)。
func objGetInt(envelope Value, path string) int {
	value := objGetPath(envelope, path)
	if number, ok := value.(float64); ok {
		return int(number)
	}
	return 0
}

// objGetPath 按点分路径逐层取子对象(每层必须还是对象)。
func objGetPath(envelope Value, path string) Value {
	current := envelope
	for _, key := range strings.Split(path, ".") {
		obj := asObj(current)
		if obj == nil {
			return nil
		}
		current, _ = obj.Get(key)
	}
	return current
}

// clipStr 按字符截断,超出部分以 … 收尾(摘要展示用)。
func clipStr(text string, max int) string {
	runes := []rune(text)
	if len(runes) <= max {
		return text
	}
	return string(runes[:max-1]) + "…"
}

// ------------------------------------------------------------------ 小工具

// prepare 取这次要打印的值,并处理 --out / --grep。
//
// 顺序是有讲究的:先按 --index 投影,再交给侧输出(--out 写文件 / --grep 筛行);
// 返回的 handled=true 表示输出已经由侧输出完成,调用方不必再打整封;
// 带 --select / --fields 时 --out 只写文件,handled=false,调用方照常打投影。
//
// 这段原来在 10 个命令里各抄了一遍(含两处一模一样的错误处理)。抄多遍的代价不是行数,
// 而是**顺序会慢慢漂移**:实测有的命令先 --out 再 --select,有的反过来 —— 同一组参数
// 在不同子命令上行为不同,是这类重复最典型的后果。
func prepare(response *Response, args *Args, out *Printer) (Value, bool, error) {
	if !response.Ok() {
		out.Failure = response.Msg()
		if out.Failure == "" {
			out.Failure = "the server reported ok=false without a message"
		}
	}
	value, err := pickIndex(response.Envelope, indexValue(args), args.Index != nil)
	if err != nil {
		return nil, false, err
	}
	handled, err := emitSideOutput(out, args, value)
	if err != nil {
		return nil, false, err
	}
	return value, handled, nil
}

// verdict 把「服务端 ok」翻成退出码。
func verdict(response *Response) int {
	if response.Ok() {
		return ExitOK
	}
	return ExitBusiness
}

func indexValue(args *Args) int {
	if args.Index == nil {
		return 0
	}
	return *args.Index
}

func pollValue(args *Args) float64 {
	if args.Poll == nil {
		return 1.0
	}
	return *args.Poll
}

func waitTimeoutValue(args *Args) float64 {
	if args.WaitTimeout == nil {
		return 600.0
	}
	return *args.WaitTimeout
}

func cmdControl(client CommandAPI, args *Args, out *Printer) (int, error) {
	method := "get_diagnostics"
	params := NewObj()
	if args.Command == "cancel" {
		method = "cancel_command"
		if args.CommandID == nil {
			return 0, usageErrorf("cancel requires COMMAND_ID from diagnose")
		}
		params.Set("commandId", *args.CommandID)
	}
	response, err := client.Command(method, params, nil, 0, method)
	if err != nil {
		return 0, err
	}
	value, handled, err := prepare(response, args, out)
	if err != nil {
		return 0, err
	}
	if !handled {
		if out.Mode == "json" {
			out.JSON(value)
		} else {
			out.Response(response, method, false, 0, false, nil)
		}
	}
	return verdict(response), nil
}

// Output failures must not hide an already failed execution or cause a replay.
func emitCommandResult(response *Response, args *Args, out *Printer, label string) (int, error) {
	code := verdict(response)
	value, handled, err := prepare(response, args, out)
	if err != nil {
		out.Warn("Output failed after execution; inspect recorded response, do not replay: " + err.Error())
		if code != ExitOK {
			return code, nil
		}
		return 0, err
	}
	if !handled || out.Mode == "json" {
		if args.Index != nil {
			if out.Mode == "json" {
				out.JSON(value)
			} else {
				out.Response(response, label, false, 0, true, value)
			}
		} else {
			out.Response(response, label, false, 0, false, nil)
		}
	}
	return code, nil
}
