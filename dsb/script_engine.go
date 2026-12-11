package main

import (
	"context"
	_ "embed"
	"errors"
	"fmt"
	"io"

	"github.com/tetratelabs/wazero"
)

//go:embed script_api.js
var scriptAPI string

func executeScript(ctx context.Context, source string, args *Obj, logs io.Writer, step func(string) Value) (result Value, err error) {
	defer func() {
		if r := recover(); r != nil {
			fault, ok := r.(scriptFault)
			if !ok {
				panic(r)
			}
			err = fault.error
		}
		if ctx.Err() != nil {
			err = ctx.Err()
		}
	}()
	config := wazero.NewRuntimeConfigInterpreter().WithCloseOnContextDone(true).WithMemoryLimitPages(1024)
	runtime := wazero.NewRuntimeWithConfig(ctx, config)
	defer runtime.Close(context.Background())
	v, err := openScriptVM(ctx, runtime, logs)
	if err != nil {
		return nil, err
	}
	init := v.checked(v.eval(scriptAPI, 0))
	exchange := v.invoke(init, v.parseJSON(EncodeJSON(args, encCompact)))

	// Compile before choosing a form. Never rerun a script after a runtime
	// exception: its earlier calls (in particular clicks) may have succeeded.
	global := true
	compiled := v.eval(source, jsCompileOnly|jsAsyncGlobal)
	if compiled == jsException {
		v.free(v.call("JS_GetException", v.js))
		global = false
		compiled = v.checked(v.eval("(async () => {\n"+source+"\n})()", jsCompileOnly))
	}
	value := v.checked(v.call("JS_EvalFunction", v.js, compiled))
	for int32(v.call("JS_PromiseState", v.js, value)) >= 0 {
		// Jobs may enqueue requests, but only Go dispatches them, one at a time.
		if int32(v.call("qjs_execute_pending_jobs", v.rt)) < 0 {
			v.checked(jsException)
		}
		state := v.call("JS_PromiseState", v.js, value)
		if state != 0 {
			value = v.call("JS_PromiseResult", v.js, value)
			if state == 2 {
				return nil, errors.New(v.text(value))
			}
			if global {
				// QuickJS async global eval fulfills with {value: completion}.
				value = v.checked(v.call("JS_GetPropertyStr", v.js, value, v.cstring("value")))
				global = false
			}
			continue
		}
		request := v.invoke(exchange)
		if request == jsUndefined {
			return nil, errors.New("unsettled Promise with no pending dsb call")
		}
		reply := v.parseJSON(EncodeJSON(step(v.text(request)), encCompact))
		v.free(request)
		v.free(v.invoke(exchange, reply))
		v.free(reply)
	}
	if v.invoke(exchange) != jsUndefined {
		return nil, errors.New("unawaited dsb call: request not dispatched")
	}
	if value == jsUndefined {
		return nil, nil
	}
	json := v.checked(v.call("JS_JSONStringify", v.js, value, jsUndefined, jsUndefined))
	if json == jsUndefined {
		return nil, fmt.Errorf("result is not JSON serializable")
	}
	return DecodeJSON(v.text(json))
}
