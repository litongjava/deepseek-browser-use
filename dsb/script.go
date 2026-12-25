package main

import (
	"encoding/json"
	"fmt"
	"io"
	"math"
	"math/big"
	"os"
	"strings"
)

func readScript(path string) (string, error) {
	file := os.Stdin
	if path != "-" {
		var err error
		if file, err = os.Open(path); err != nil {
			return "", usageErrorf("read script: %v", err)
		}
		defer file.Close()
	}
	const limit = 1 << 20
	b, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil || len(b) > limit {
		return "", usageErrorf("cannot read script (maximum 1 MiB)")
	}
	return strings.TrimPrefix(string(b), "\ufeff"), nil
}

// exactScriptArgs passes integers beyond JavaScript's safe range as strings. As numbers they would
// be rounded, or rejected by page.evaluate, so long IDs could not be used in a script.
func exactScriptArgs(value Value) Value {
	switch v := value.(type) {
	case json.Number:
		n, ok := new(big.Int).SetString(v.String(), 10)
		if ok && n.CmpAbs(big.NewInt(1<<53-1)) > 0 { return v.String() }
	case []Value:
		for i := range v { v[i] = exactScriptArgs(v[i]) }
	case *Obj:
		for _, key := range v.Keys() { v.Set(key, exactScriptArgs(objGet(v, key))) }
	}
	return value
}

func cmdScript(client *Client, args *Args, out *Printer) (int, error) {
	if args.Timeout < .001 || args.Timeout > 900 || math.IsNaN(args.Timeout) || args.Index != nil {
		return 0, usageErrorf("script requires --timeout .001..900 seconds and does not support --index")
	}
	vars, err := parseKV(args.Var)
	if err != nil {
		return 0, err
	}
	for _, pair := range args.ArgFiles {
		key,path,ok := strings.Cut(pair,"=")
		if !ok || key == "" || path == "" || path == "-" || vars.Has(key) { return 0,usageErrorf("--arg-file requires a unique K=FILE") }
		text,err := readScript(path); if err != nil { return 0,err }
		if alwaysTextParams[key] { vars.Set(key,text) } else { vars.Set(key,parseValue(text)) }
	}
	vars = exactScriptArgs(vars).(*Obj)
	source := derefOr(args.Inline, "")
	if args.File != nil {
		source, err = readScript(*args.File)
		if err != nil {
			return 0, err
		}
	}
	if len(source) > 1<<20 || strings.TrimSpace(source) == "" {
		return 0, usageErrorf("expected nonempty script of at most 1 MiB")
	}
	params := ObjOf("code", source, "args", vars, "timeoutMs", numberFromInt(int(args.Timeout*1000)), "state", args.ScriptState, "sensitive", args.Sensitive)
	if args.FailureScreenshot { params.Set("failureScreenshot", true) }
	client.AutoStart = false
	if args.Verbose { client.Diagnostics = true }
	variant := "run_script"
	if args.Out != nil { variant = "" }
	response, err := client.Command("run_script", params, nil, args.Timeout+5, variant)
	if err != nil {
		return 0, err
	}
	data := response.Data()
	artifacts := asArray(objGet(data, "artifacts"))
	for _, artifact := range artifacts {
		if !args.Sensitive {
			fmt.Fprintf(out.ErrOut, "artifact %s (%s bytes)\n", objStr(artifact, "path"), pyStr(objGet(artifact, "size")))
		}
	}
	if !response.Ok() {
		msg := response.Msg()
		if strings.Contains(msg, "run_script") && (strings.Contains(msg, "unsupported method") || strings.Contains(msg, "不支持") || strings.Contains(msg, "unknown method")) {
			out.Warn("run_script unavailable: update/restart the server")
		} else {
			printScriptError(out.ErrOut, msg, data, args.Verbose)
		}
	}
	if args.DownloadDir != nil {
		for _, artifact := range artifacts {
			if err := downloadArtifact(client, *args.DownloadDir, artifact); err != nil {
				return 0, fmt.Errorf("download artifact: %w (script already ran; do not replay)", err)
			}
		}
	}
	if !response.Ok() { return ExitBusiness, nil }
	for _, line := range asArray(objGet(data, "logs")) {
		fmt.Fprintln(out.ErrOut, pyStr(line))
	}
	value := objGet(data, "result")
	if args.Verbose { scriptDiagnostics(out.ErrOut, data) }
	if args.ScriptState {
		value = ObjOf("result", value, "state", objGet(data, "state"))
	}
	text, count := EncodeJSON(value, encCompact), pyStr(objGet(data, "stepCount"))
	projecting := out.Select != nil || len(out.Fields) > 0
	if args.Out != nil {
		if err := writeTextFile(*args.Out, text+"\n"); err != nil {
			return 0, usageErrorf("write result: %v (script already ran; do not replay)", err)
		}
		if !projecting {
			out.Line(fmt.Sprintf("script OK steps=%s out=%s", count, *args.Out))
			return ExitOK, nil
		}
	}
	switch {
	case projecting:
		out.JSON(value)
	case args.Compact:
		out.Line(fmt.Sprintf("script OK steps=%s result=%s", count, compactText(text, 400)))
	case args.Raw:
		out.Line(pyStr(value))
	default:
		out.Line(text)
	}
	return ExitOK, nil
}
