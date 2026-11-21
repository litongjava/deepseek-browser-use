package main

// `dsb server` 子命令族:管理后端服务的生命周期。
//
// 子命令:init / build / start / stop / restart / status / logs。
// 这一族不需要连服务也能跑(status 与 start 自己会探活),所以它们不走 Client 那套。

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// filepathAbs 是 filepath.Abs 的短别名,让 server.go 的 import 少一层。
func filepathAbs(path string) (string, error) { return filepath.Abs(path) }

// cmdServer 派发 server 的子动作。
func cmdServer(args *Args, out *Printer) (int, error) {
	action := ""
	if len(args.Positionals) > 0 {
		action = args.Positionals[0]
	}
	if action == "" {
		return 0, usageErrorf("server 需要一个动作:init / build / start / stop / restart / status / logs / wipe-profile / target")
	}

	switch action {
	case "init":
		return cmdServerInit(args, out)
	case "build":
		return cmdServerBuild(args, out)
	case "target":
		return cmdServerTarget(args, out)
	}

	// start / stop / restart / status / logs 都作用于「某个端口上的后端」,端口一律以
	// resolveEndpoint 的解析结果为准 —— 与 tasks / state / run 等所有命令共用同一套优先级:
	//
	//	--base-url > --use <名字> > --host/--port > DSB_BASE_URL/DSB_HOST/DSB_PORT > 配置文件 > 默认
	//
	// 以前这里只看命令行字面上的 --port(不认 --use、不认环境变量、不认配置文件里的端口),
	// 于是在「多后端」这种正是要按端口区分实例的用法下:
	// server start 起在 10049、server stop 停 10049、server logs 读 10049 的日志,
	// 而 tasks / state / run 连的是配置文件里的另一个端口 —— 两个后端、两套任务表,
	// 不需要任何竞态就能同时存在。
	endpoint, err := resolveEndpoint(args)
	if err != nil {
		return 0, err
	}

	switch action {
	case "start":
		return cmdServerStart(args, out, endpoint)
	case "stop":
		if code, guardErr := guardActiveTasks(args, out, endpoint, "stop"); guardErr != nil || code != ExitOK {
			return code, guardErr
		}
		return cmdServerStop(args, out, endpoint)
	case "restart":
		if code, guardErr := guardActiveTasks(args, out, endpoint, "restart"); guardErr != nil || code != ExitOK {
			return code, guardErr
		}
		if code, stopErr := cmdServerStop(args, out, endpoint); stopErr != nil || code != ExitOK {
			return code, stopErr
		}
		return cmdServerStart(args, out, endpoint)
	case "wipe-profile":
		return cmdServerWipeProfile(args, out, endpoint)
	case "status":
		return cmdServerStatus(args, out, endpoint)
	case "logs":
		return cmdServerLogs(args, out, endpoint)
	}
	return 0, usageErrorf("server 不认识这个动作:%s(要 init / build / start / stop / restart / status / logs / wipe-profile / target)", action)
}

// cmdServerTarget 管理「具名目标」:把一个主机+端口记个名字,之后用 `dsb --use <名字>` 就能连。
//
// 用途是「服务在别的机器上」或「本机同时跑了好几个实例(不同端口)」时,不用每次敲 IP 和端口。
func cmdServerTarget(args *Args, out *Printer) (int, error) {
	// server target <动作> [名字] —— 第一个位置参数是 target,第二个是子动作,第三个是名字
	// (args.Positionals 里已含 "target")
	rest := args.Positionals
	if len(rest) < 2 {
		return 0, usageErrorf("server target 需要一个动作:list / add / remove\n" +
			"例:dsb server target add lab --host 10.0.0.5 --port 10049")
	}
	action := rest[1]
	name := ""
	if len(rest) > 2 {
		name = rest[2]
	}

	config, path, err := loadConfig()
	if err != nil {
		return 0, err
	}
	if config.Targets == nil {
		config.Targets = map[string]Target{}
	}

	switch action {
	case "list":
		if len(config.Targets) == 0 {
			out.Line(fmt.Sprintf("还没有登记任何目标(%s)", path))
			out.Line("加一个:dsb server target add <名字> --host <主机> --port <端口>")
			return ExitOK, nil
		}
		names := make([]string, 0, len(config.Targets))
		for targetName := range config.Targets {
			names = append(names, targetName)
		}
		sort.Strings(names)

		if args.JSON {
			items := make([]Value, 0, len(names))
			for _, targetName := range names {
				items = append(items, describeTarget(targetName, config.Targets[targetName]))
			}
			out.JSON(items)
			return ExitOK, nil
		}
		out.Line(fmt.Sprintf("已登记的目标(%s):", path))
		for _, targetName := range names {
			target := config.Targets[targetName]
			host := target.Host
			if host == "" {
				host = DefaultHost
			}
			port := target.Port
			if port == 0 {
				port = DefaultPort
			}
			scope := "远端"
			if isLocalHost(host) {
				scope = "本机"
			}
			line := fmt.Sprintf("  %-12s %s:%d(%s)", targetName, host, port, scope)
			if target.RepoDir != "" {
				line += "  repo=" + target.RepoDir
			}
			if target.Note != "" {
				line += "  # " + target.Note
			}
			out.Line(line)
		}
		out.Line("用法:dsb --use <名字> <子命令>")
		return ExitOK, nil

	case "add":
		if name == "" {
			return 0, usageErrorf("要个名字:dsb server target add <名字> --host <主机> --port <端口>")
		}
		host := configDefaultHost(config)
		if args.Host != nil {
			host = *args.Host
		}
		port := configDefaultPort(config)
		if args.Port != nil {
			port = *args.Port
		}
		target := Target{Host: host, Port: port, Note: derefOr(args.Note, "")}
		// 本机目标才记仓库位置(远端仓库在本机找不到)
		if isLocalHost(host) {
			if repoDir := derefOr(args.RepoDir, ""); repoDir != "" {
				target.RepoDir = repoDir
			} else if config.RepoDir != "" {
				target.RepoDir = config.RepoDir
			}
		}
		config.Targets[name] = target
		written, err := saveConfig(config)
		if err != nil {
			return 0, err
		}
		out.Line(fmt.Sprintf("已登记目标 %s = %s(%s)", name,
			baseURLFor(target.Host, target.Port), scopeOf(target.Host)))
		out.Line(fmt.Sprintf("  写入 %s", written))
		out.Line(fmt.Sprintf("  用法:dsb --use %s health", name))
		return ExitOK, nil

	case "remove":
		if name == "" {
			return 0, usageErrorf("要个名字:dsb server target remove <名字>")
		}
		if _, ok := config.Targets[name]; !ok {
			return 0, unknownTargetError(name, config, path)
		}
		delete(config.Targets, name)
		if _, err := saveConfig(config); err != nil {
			return 0, err
		}
		out.Line(fmt.Sprintf("已删除目标 %s", name))
		return ExitOK, nil
	}
	return 0, usageErrorf("server target 不认识这个动作:%s(要 list / add / remove)", action)
}

// describeTarget 把目标渲染成 JSON 对象。
func describeTarget(name string, target Target) Value {
	host := target.Host
	if host == "" {
		host = DefaultHost
	}
	port := target.Port
	if port == 0 {
		port = DefaultPort
	}
	item := ObjOf("name", name, "host", host, "port", numberFromInt(port),
		"baseUrl", baseURLFor(host, port), "local", isLocalHost(host))
	if target.RepoDir != "" {
		item.Set("repoDir", target.RepoDir)
	}
	if target.Note != "" {
		item.Set("note", target.Note)
	}
	return item
}

func scopeOf(host string) string {
	if isLocalHost(host) {
		return "本机"
	}
	return "远端"
}

// cmdServerBuild 构建当前代码的后端 jar,归档进 releases/<commit>/。
func cmdServerBuild(args *Args, out *Printer) (int, error) {
	repoDir, source, err := resolveRepoDir(derefOr(args.RepoDir, ""))
	if err != nil {
		return 0, err
	}
	out.Line(fmt.Sprintf("仓库目录:%s(来源:%s)", repoDir, source))
	artifact, err := buildBackend(repoDir, out)
	if err != nil {
		if _, ok := asTransport(err); ok {
			out.Warn("ERROR " + err.Error())
			return ExitTransport, nil
		}
		return 0, err
	}
	out.Line(fmt.Sprintf("构建完成:%s", artifact))
	out.Line("提示:服务在跑的话,`dsb server restart` 才会用上新构建的这份")
	return ExitOK, nil
}

// cmdServerInit 写配置文件,记住仓库在哪(顺带记下默认目标)。
func cmdServerInit(args *Args, out *Printer) (int, error) {
	explicit := derefOr(args.RepoDir, "")
	repoDir, source, err := resolveRepoDir(explicit)
	if err != nil {
		return 0, err
	}
	// 校验一下这个目录确实像仓库,免得写进去一个填错的路径,以后每次启动都失败
	if !looksLikeRepo(repoDir) {
		return 0, usageErrorf("%s 不像仓库根(里面没有 playwright-server/)。来源:%s", repoDir, source)
	}
	absolute, err := absPath(repoDir)
	if err != nil {
		return 0, usageErrorf("路径解析失败:%v", err)
	}

	// 保留已有配置(尤其是 targets),只改这几个字段 —— 别把用户登记过的目标冲掉
	config, _, err := loadConfig()
	if err != nil {
		return 0, err
	}
	if config.Targets == nil {
		config.Targets = map[string]Target{}
	}
	config.RepoDir = absolute
	if args.Jar != nil {
		config.Jar = *args.Jar
	}
	if args.Host != nil {
		config.Host = *args.Host
	}
	if args.Port != nil {
		config.Port = *args.Port
	}
	written, err := saveConfig(config)
	if err != nil {
		return 0, err
	}
	out.Line(fmt.Sprintf("已写入 %s", written))
	out.Line(fmt.Sprintf("  repoDir=%s", config.RepoDir))
	if config.Jar != "" {
		out.Line(fmt.Sprintf("  jar=%s", config.Jar))
	}
	if config.Host != "" || config.Port != 0 {
		out.Line(fmt.Sprintf("  默认目标=%s", baseURLFor(configDefaultHost(config), configDefaultPort(config))))
	}
	if source != "配置文件" {
		out.Line(fmt.Sprintf("  (仓库来源:%s)", source))
	}
	return ExitOK, nil
}

// cmdServerStart 起服务(已在跑就复用)。
//
// endpoint 由 cmdServer 统一解析后传进来:端口不在这里另算一遍,
// 免得 start 和 stop / logs / tasks 各算各的,落到不同实例上。
func cmdServerStart(args *Args, out *Printer, endpoint Endpoint) (int, error) {
	// 远端目标起不了:进程在别人机器上
	if !endpoint.Local {
		return 0, usageErrorf("目标 %s 不是本机,dsb 只能在本地拉起后端。\n"+
			"提示:远端服务需要在那台机器上自己起(把 dsb 和仓库放到那边,或手工 java -jar)",
			endpoint.BaseURL)
	}

	repoDir, source, err := resolveRepoDir(derefOr(args.RepoDir, ""))
	if err != nil {
		return 0, err
	}
	out.Line(fmt.Sprintf("仓库目录:%s(来源:%s)", repoDir, source))
	out.Line(fmt.Sprintf("服务地址:%s(来源:%s)", endpoint.BaseURL, endpoint.Origin))

	// 配置文件不存在但探测到了仓库,顺手记一份:下次在别的目录也能直接用
	if config, path, err := loadConfig(); err == nil && path != "" {
		if _, statErr := os.Stat(path); os.IsNotExist(statErr) {
			config.RepoDir = repoDir
			if _, saveErr := saveConfig(config); saveErr == nil {
				out.Line(fmt.Sprintf("已记下仓库位置:%s", path))
			}
		}
	}

	timeout := DefaultStartupTimout
	if args.Timeout > 0 {
		timeout = args.Timeout
	}
	if _, err := startBackend(repoDir, endpoint.Port, derefOr(args.Engine, ""), derefOr(args.Jar, ""), timeout, out); err != nil {
		if _, ok := asTransport(err); ok {
			out.Warn("ERROR " + err.Error())
			return ExitTransport, nil
		}
		return 0, err
	}
	return ExitOK, nil
}

// cmdServerStop 停服务。
//
// endpoint 同上:停的必须是 start 起的那个实例,否则会停错端口上的后端。
func cmdServerStop(args *Args, out *Printer, endpoint Endpoint) (int, error) {
	// 远端进程停不了(和 start 一样的道理)
	if !endpoint.Local {
		return 0, usageErrorf("目标 %s 不是本机,dsb 只能停本机的后端。\n"+
			"提示:远端服务需要在那台机器上停(HTTP shutdown 也可以:POST %s/playwright/command {\"method\":\"shutdown\"})",
			endpoint.BaseURL, endpoint.BaseURL)
	}
	repoDir, _, err := resolveRepoDir(derefOr(args.RepoDir, ""))
	if err != nil {
		return 0, err
	}
	if err := stopBackend(repoDir, endpoint.Port, args.KeepBrowser, out); err != nil {
		return 0, err
	}
	return ExitOK, nil
}

// cmdServerStatus 打印服务状态。
//
// endpoint 由 cmdServer 解析后传进来:地址以它为准,
// 而 pid/jar 这类本机信息只在本地目标才有意义。
func cmdServerStatus(args *Args, out *Printer, endpoint Endpoint) (int, error) {
	port := endpoint.Port

	repoDir, source, err := resolveRepoDir(derefOr(args.RepoDir, ""))
	if err != nil {
		// status 不该因为找不到仓库就失败:至少把「服务在不在」报出来
		repoDir, source = "", "找不到"
	}
	if !endpoint.Local {
		// 远端目标:不猜仓库、不查 pid,只报「连得上吗」
		repoDir, source = "", "远端目标不适用"
	}
	layout := ServerLayout{RepoDir: repoDir, Port: port}
	baseURL := endpoint.BaseURL
	healthy := probeHealth(baseURL)

	pid := 0
	pidAlive := false
	if repoDir != "" {
		if parsed, err := readPid(layout.pidFile()); err == nil {
			pid = parsed
			pidAlive = processAlive(parsed)
		}
	}
	// 全部候选都列出来,而不只是「当前会选中的那个」——
	// 排查时最常问的就是「为什么跑的是这份、还有没有更新的」,只报一个路径答不了。
	candidates := []JarCandidate{}
	if repoDir != "" {
		candidates = collectJarCandidates(repoDir, "")
	}
	selected := ""
	if len(candidates) > 0 {
		selected = candidates[0].Path
	}
	running := runningJar(baseURL, healthy, layout)
	restartNeeded := running != "" && selected != "" && !samePath(running, selected)
	activeTasks := -1
	taskDetails := []activeTask{}
	if healthy {
		if count, details, taskErr := readTaskList(baseURL); taskErr == nil {
			activeTasks = count
			taskDetails = details
		}
	}

	if args.JSON {
		result := ObjOf("baseUrl", baseURL, "port", numberFromInt(port), "healthy", healthy,
			"local", endpoint.Local, "endpointSource", endpoint.Origin)
		if repoDir != "" {
			result.Set("repoDir", repoDir)
			result.Set("repoSource", source)
			result.Set("pidFile", layout.pidFile())
			result.Set("outLog", layout.outLog())
			result.Set("errLog", layout.errLog())
			if pid != 0 {
				result.Set("pid", numberFromInt(pid))
				result.Set("pidAlive", pidAlive)
			}
			if selected != "" {
				result.Set("jar", selected)
			}
			items := make([]Value, 0, len(candidates))
			for _, candidate := range candidates {
				item := ObjOf("path", candidate.Path, "source", candidate.Source,
					"selected", candidate.Path == selected)
				if candidate.Detail != "" {
					item.Set("detail", candidate.Detail)
				}
				if !candidate.ModTime.IsZero() {
					item.Set("modTime", candidate.ModTime.Format(time.RFC3339))
				}
				items = append(items, item)
			}
			result.Set("candidates", items)
			if running != "" {
				result.Set("runningJar", running)
				result.Set("restartNeeded", restartNeeded)
			}
		}
		if activeTasks >= 0 {
			result.Set("activeTasks", numberFromInt(activeTasks))
		}
		out.JSON(result)
		return ExitOK, nil
	}

	health := "没起"
	if healthy {
		health = "健康"
	}
	scope := "本机"
	if !endpoint.Local {
		scope = "远端"
	}
	out.Line(fmt.Sprintf("服务地址:%s(%s,%s;来源:%s)", baseURL, health, scope, endpoint.Origin))
	if !endpoint.Local {
		// 远端目标:pid / jar / 日志都在那台机器上,这里只说清「连得上吗」,不假装知道更多
		out.Line("远端目标:进程、jar、日志都在那台机器上,这里看不到")
		if !healthy {
			out.Line("连不上:确认那台机器上服务起了、端口开着、防火墙放行(远端不能自动拉起)")
		}
		return ExitOK, nil
	}
	if repoDir == "" {
		out.Line("仓库目录:找不到(跑 `dsb server init --repo-dir <仓库根>` 记一下)")
		return ExitOK, nil
	}
	out.Line(fmt.Sprintf("仓库目录:%s(来源:%s)", repoDir, source))
	if pid != 0 {
		state := "已退出"
		if pidAlive {
			state = "在运行"
		}
		out.Line(fmt.Sprintf("进程:%d(%s)", pid, state))
	} else {
		out.Line("进程:没有 pid 文件")
	}
	if running != "" {
		out.Line(fmt.Sprintf("运行中的 jar:%s", running))
		if restartNeeded {
			out.Line(fmt.Sprintf("需要重启:运行中的不是最新构建(最新 %s);用 dsb server restart --when-idle", selected))
		} else {
			out.Line("已是最新构建")
		}
	}
	if activeTasks >= 0 {
		out.Line(fmt.Sprintf("活动任务:%d", activeTasks))
		for _, task := range taskDetails {
			out.Line("  - " + describeTask(task))
		}
	}
	if len(candidates) == 0 {
		out.Line("后端 jar:没找到(跑 `dsb server build` 构建一份)")
	} else {
		out.Line("后端 jar(按优先级,★ = 启动时会用的那份):")
		for _, candidate := range candidates {
			mark := "  "
			if candidate.Path == selected {
				mark = "★ "
			}
			out.Line(mark + describeCandidate(candidate))
		}
	}
	out.Line(fmt.Sprintf("日志:%s", layout.outLog()))
	return ExitOK, nil
}

// cmdServerLogs 打印该端口日志的尾部。
//
// 端口同样来自统一解析:读的必须是这个实例的日志(每个端口的日志文件是分开的)。
func cmdServerLogs(args *Args, out *Printer, endpoint Endpoint) (int, error) {
	port := endpoint.Port
	repoDir, _, err := resolveRepoDir(derefOr(args.RepoDir, ""))
	if err != nil {
		return 0, err
	}
	lines := 40
	if args.Lines != nil {
		lines = *args.Lines
	}
	layout := ServerLayout{RepoDir: repoDir, Port: port}
	out.Log(fmt.Sprintf("==== %s ====", layout.outLog()))
	if text := tailFile(layout.outLog(), lines); text != "" {
		out.Log(text)
	} else {
		out.Log("(空)")
	}
	if errorText := tailFile(layout.errLog(), lines); errorText != "" {
		out.Log(fmt.Sprintf("==== %s ====", layout.errLog()))
		out.Log(errorText)
	}
	return ExitOK, nil
}

// absPath 取绝对路径。
func absPath(path string) (string, error) {
	if strings.HasPrefix(path, "~") {
		home, err := os.UserHomeDir()
		if err != nil {
			return "", err
		}
		path = home + strings.TrimPrefix(path, "~")
	}
	return filepathAbs(path)
}

// runningJar names the jar the live process runs: the service's own report first, then the pid file.
func runningJar(baseURL string, healthy bool, layout ServerLayout) string {
	if healthy {
		if info, ok := probeHealthInfoAttempts(baseURL, 3, 1); ok && info.Jar != "" && strings.HasSuffix(info.Jar, ".jar") {
			return info.Jar
		}
	}
	if layout.RepoDir == "" {
		return ""
	}
	record, err := readPidRecord(layout.pidFile())
	if err != nil || !processAlive(record.PID) {
		return ""
	}
	return record.Jar
}

func samePath(left string, right string) bool {
	return filepath.Clean(left) == filepath.Clean(right)
}

// readActiveTasks returns how many tasks the service holds and how many requests they have in flight.
func readActiveTasks(baseURL string) (int, int, error) {
	count, _, err := readTaskList(baseURL)
	return count, 0, err
}

// activeTask 是 list_tasks 里一个任务的摘要(id/title/inflight)。
type activeTask struct {
	id       int
	title    string
	inflight int
}

// readTaskList 拉回活动任务明细:status 把「哪个任务在挡 restart」直接说出来,
// restart --when-idle 等待时也用它打印进度,不用再单独查一次 tasks。
func readTaskList(baseURL string) (int, []activeTask, error) {
	client, err := NewClient(ClientOptions{BaseURL: baseURL, TaskID: DefaultTaskID,
		Timeout: 5, Session: "", Record: false, AutoStart: false})
	if err != nil {
		return 0, nil, err
	}
	response, err := client.Command("list_tasks", NewObj(), nil, 5, "list_tasks")
	if err != nil {
		return 0, nil, err
	}
	if !response.Ok() {
		return 0, nil, fmt.Errorf("list_tasks failed: %s", response.Msg())
	}
	tasks := asArray(objGet(response.Data(), "tasks"))
	inflight := 0
	details := make([]activeTask, 0, len(tasks))
	for _, task := range tasks {
		obj := asObj(task)
		item := activeTask{id: healthIntField(obj, "id"), title: healthTextField(obj, "title"),
			inflight: healthIntField(obj, "inflight")}
		inflight += item.inflight
		details = append(details, item)
	}
	return len(tasks), details, nil
}

// describeTask 一行任务的摘要:「#id 标题(inflight=N)」;标题空时只给 id。
func describeTask(task activeTask) string {
	text := fmt.Sprintf("#%d", task.id)
	if task.title != "" {
		text += " " + clipStr(task.title, 60)
	}
	if task.inflight > 0 {
		text += fmt.Sprintf("(%d 个请求在途)", task.inflight)
	}
	return text
}

// describeTasks 多行任务摘要,空清单返回空串。
func describeTasks(details []activeTask) string {
	lines := make([]string, 0, len(details))
	for _, task := range details {
		lines = append(lines, "  - "+describeTask(task))
	}
	return strings.Join(lines, "\n")
}

// idlePollSeconds and idleConfirmations: a task list that empties for one poll is often just a handover between tasks.
const (
	idlePollSeconds    = 2.0
	idleConfirmations  = 2
	defaultIdleTimeout = 600.0
)

// guardActiveTasks protects tasks owned by other sessions: stopping the service destroys them with no warning.
func guardActiveTasks(args *Args, out *Printer, endpoint Endpoint, action string) (int, error) {
	if args.Force && args.WhenIdle {
		return 0, usageErrorf("--force 与 --when-idle 不能同用")
	}
	if args.Force || !endpoint.Local || !probeHealth(endpoint.BaseURL) {
		return ExitOK, nil
	}
	count, details, err := readTaskList(endpoint.BaseURL)
	if err != nil {
		// A service too old or too broken to list tasks must still be stoppable.
		out.Warn("[warn] 读不到任务列表,无法确认是否有活动任务:" + err.Error())
		return ExitOK, nil
	}
	if count == 0 {
		return ExitOK, nil
	}
	if !args.WhenIdle {
		out.Warn(fmt.Sprintf("这个服务还有 %d 个活动任务,%s 会中断它们。没有执行 %s。"+
			"等它们结束用 --when-idle,确定要中断用 --force\n%s", count, action, action,
			describeTasks(details)))
		return ExitBusiness, nil
	}
	timeout := defaultIdleTimeout
	if args.IdleTimeout != nil {
		timeout = *args.IdleTimeout
	}
	out.Line(fmt.Sprintf("等待 %d 个活动任务结束(最多 %.0f 秒):", count, timeout))
	out.Line(describeTasks(details))
	return waitForIdle(endpoint.BaseURL, timeout, action, out, readTaskList, time.Sleep)
}

// waitForIdle polls until the service stays empty; the read and sleep functions are injected for tests.
// 等待期间每次轮询都打印当前还剩哪些任务,卡住时不用再单独查 tasks。
func waitForIdle(baseURL string, timeout float64, action string, out *Printer,
	read func(string) (int, []activeTask, error), sleep func(time.Duration)) (int, error) {
	confirmed := 0
	lastDescription := ""
	for waited := 0.0; ; waited += idlePollSeconds {
		count, details, err := read(baseURL)
		if err != nil {
			// The service may have gone away by itself; the caller's stop handles that case.
			return ExitOK, nil
		}
		if count == 0 {
			confirmed++
			if confirmed >= idleConfirmations {
				return ExitOK, nil
			}
		} else {
			confirmed = 0
			// 只在任务清单变化时再打一行,免得每 2 秒刷一屏
			if description := describeTasks(details); description != lastDescription {
				out.Line(fmt.Sprintf("还有 %d 个活动任务:", count))
				out.Line(description)
				lastDescription = description
			}
		}
		if waited >= timeout {
			out.Warn(fmt.Sprintf("等了 %.0f 秒仍有 %d 个活动任务。没有执行 %s", timeout, count, action))
			return ExitBusiness, nil
		}
		sleep(time.Duration(idlePollSeconds * float64(time.Second)))
	}
}

// cmdServerWipeProfile deletes one port's persistent profile, the only place its logins survive on this machine.
func cmdServerWipeProfile(args *Args, out *Printer, endpoint Endpoint) (int, error) {
	if !endpoint.Local {
		return 0, usageErrorf("目标 %s 不是本机,wipe-profile 只能在本机执行", endpoint.BaseURL)
	}
	repoDir, _, err := resolveRepoDir(derefOr(args.RepoDir, ""))
	if err != nil {
		return 0, err
	}
	if probeHealth(endpoint.BaseURL) {
		return 0, usageErrorf("端口 %d 的服务还在运行。先 dsb server stop --port %d,再清理", endpoint.Port, endpoint.Port)
	}
	layout := ServerLayout{RepoDir: repoDir, Port: endpoint.Port}
	target := layout.profileDir()
	targets := append([]string{target}, sideProfileDirs(target)...)
	if !args.Yes {
		return 0, usageErrorf("这会删除 %s 和其中的所有登录状态。确认后加 --yes", strings.Join(targets, "、"))
	}
	removed := 0
	for _, dir := range targets {
		if _, statErr := os.Lstat(dir); os.IsNotExist(statErr) {
			continue
		}
		if err := os.RemoveAll(dir); err != nil {
			return 0, transportErrorf("删除 %s 失败:%v", dir, err)
		}
		out.Line("已删除 profile:" + dir)
		removed++
	}
	if removed == 0 {
		out.Line("没有需要清理的 profile:" + target)
	}
	return ExitOK, nil
}

// sideProfileDirs lists the profiles of browsers the service starts beside its main one, such as
// a headed window on display :1 next to a headless browser. They sit next to the main profile as
// <profile>-display-<n> and <profile>-headless and hold their own logins.
func sideProfileDirs(main string) []string {
	dirs, _ := filepath.Glob(main + "-display-*")
	if _, err := os.Lstat(main + "-headless"); err == nil {
		dirs = append(dirs, main+"-headless")
	}
	return dirs
}
