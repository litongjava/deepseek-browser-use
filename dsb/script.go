package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"strings"
	"time"
)

const scriptMaxSteps = 200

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
	if err != nil {
		return "", usageErrorf("read script: %v", err)
	}
	if len(b) > limit {
		return "", usageErrorf("script source exceeds 1 MiB")
	}
	return strings.TrimPrefix(string(b), "\ufeff"), nil
}

func cmdScript(client *Client, args *Args, out *Printer) (int, error) {
	duration := time.Duration(args.Timeout * float64(time.Second))
	if duration <= 0 || args.Index != nil {
		return 0, usageErrorf("script requires a positive finite --timeout and does not support --index")
	}
	vars, err := parseKV(args.Var)
	if err != nil {
		return 0, err
	}
	source, err := readScript(*args.File)
	if err != nil {
		return 0, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), duration)
	defer cancel()
	client.AutoStart = false // A script never starts a service or replays a request.
	runner := scriptRunner{ctx: ctx, client: client, sensitive: args.Sensitive}
	value, err := executeScript(ctx, source, vars, out.ErrOut, runner.step)
	if err != nil {
		out.Warn(fmt.Sprintf("script step %d: %s", runner.steps, compactText(redactBodyText(err.Error()), 600)))
		return ExitBusiness, nil
	}
	text := EncodeJSON(value, encCompact)
	projecting := out.Select != nil || len(out.Fields) > 0
	if args.Out != nil {
		if err := writeTextFile(*args.Out, text+"\n"); err != nil {
			return 0, usageErrorf("write result: %v (script already ran; do not replay)", err)
		}
		if !projecting {
			out.Line(fmt.Sprintf("script OK steps=%d out=%s", runner.steps, *args.Out))
			return ExitOK, nil
		}
	}
	switch {
	case projecting:
		out.JSON(value)
	case args.Compact:
		out.Line(fmt.Sprintf("script OK steps=%d result=%s", runner.steps, compactText(text, 400)))
	default:
		out.Line(text)
	}
	return ExitOK, nil
}

type scriptRunner struct {
	ctx       context.Context
	client    CommandAPI
	sensitive bool
	steps     int
}

func (s *scriptRunner) step(request string) Value {
	s.steps++
	if s.steps > scriptMaxSteps {
		panic(scriptFault{fmt.Errorf("maximum of %d steps exceeded", scriptMaxSteps)})
	}
	failure := func(code Value, message string) Value {
		return ObjOf("error", ObjOf("step", numberFromInt(s.steps), "code", code, "message", message))
	}
	deadline, _ := s.ctx.Deadline()
	remaining := time.Until(deadline)
	if remaining <= 0 {
		panic(scriptFault{context.DeadlineExceeded})
	}
	item, err := DecodeJSON(request)
	params := asObj(objGet(item, "params"))
	if err != nil || params == nil {
		return failure("INVALID_PARAMS", "params must be a JSON object")
	}
	if objStr(item, "kind") == "sleep" {
		n, _ := objGet(params, "ms").(json.Number)
		ms, err := n.Int64()
		if err != nil || ms < 0 || ms > 30000 {
			return failure("INVALID_PARAMS", "sleep expects an integer from 0 to 30000 ms")
		}
		select {
		case <-time.After(time.Duration(ms) * time.Millisecond):
			return ObjOf("value", nil)
		case <-s.ctx.Done():
			panic(scriptFault{s.ctx.Err()})
		}
	}
	method := objStr(item, "method")
	if strings.TrimSpace(method) == "" {
		return failure("INVALID_PARAMS", "method must be a non-empty string")
	}
	if s.sensitive {
		params.Set("sensitive", true)
	}
	response, err := s.client.Command(method, params, nil, remaining.Seconds(), method)
	if err != nil {
		return failure("TRANSPORT_ERROR", err.Error())
	}
	if !response.Ok() {
		code := objGet(response.Data(), "errorCode")
		if code == nil {
			code = objGet(response.Envelope, "code")
		}
		return failure(code, firstNonEmpty(response.Msg(), method+" failed"))
	}
	return ObjOf("value", response.Envelope)
}
