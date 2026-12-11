package main

import (
	"context"
	"fmt"
	"io"

	"github.com/Gaurav-Gosain/quickjs/wasm"
	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/api"
	"github.com/tetratelabs/wazero/imports/wasi_snapshot_preview1"
)

// QuickJS-ng's wasm32 ABI uses 64-bit JSValues (tag in the high word).
const (
	jsUndefined   = 3 << 32
	jsException   = 6 << 32
	jsCompileOnly = 1 << 5
	jsAsyncGlobal = 1 << 7
)

type scriptFault struct{ error }

type scriptVM struct {
	ctx          context.Context
	mod          api.Module
	rt, js, file uint64
}

// Instantiate the bare engine, not a JS shell: no module loader, mounts,
// environment, sockets, inherited stdio or exported Go objects. Interpreter
// mode avoids a machine-code compilation pass on every CLI invocation.
func openScriptVM(ctx context.Context, runtime wazero.Runtime, logs io.Writer) (*scriptVM, error) {
	if _, err := wasi_snapshot_preview1.Instantiate(ctx, runtime); err != nil {
		return nil, err
	}
	log := func(_ context.Context, m api.Module, ptr, size uint32) {
		if b, ok := m.Memory().Read(ptr, size); ok {
			_, _ = logs.Write(b)
		}
	}
	noCallback := func(uint32, uint32, uint32, uint32) uint32 { panic("Go callbacks are not exposed") }
	_, err := runtime.NewHostModuleBuilder("env").NewFunctionBuilder().WithFunc(log).Export("host_log").
		NewFunctionBuilder().WithFunc(noCallback).Export("host_call_go").Instantiate(ctx)
	if err != nil {
		return nil, err
	}
	m, err := runtime.Instantiate(ctx, wasm.QuickJS)
	if err != nil {
		return nil, err
	}
	v := &scriptVM{ctx: ctx, mod: m}
	v.rt = v.call("qjs_new_runtime")
	v.call("qjs_set_memory_limit", v.rt, 32<<20)
	v.js = v.call("qjs_new_context", v.rt)
	if v.js == 0 {
		return nil, fmt.Errorf("cannot allocate QuickJS context")
	}
	v.file = v.cstring("dsb-script.js")
	v.call("qjs_std_add_console", v.js)
	return v, nil
}

// A trap (including deadline cancellation) invalidates the instance. Unwind
// the whole script, never turn a trap into a catchable/retryable step error.
func (v *scriptVM) call(name string, args ...uint64) uint64 {
	results, err := v.mod.ExportedFunction(name).Call(v.ctx, args...)
	if err != nil {
		panic(scriptFault{err})
	}
	if len(results) == 0 {
		return 0
	}
	return results[0]
}

func (v *scriptVM) cstring(s string) uint64 {
	p := v.call("js_malloc", v.js, uint64(len(s))+1)
	m := v.mod.Memory()
	if p == 0 || !m.WriteString(uint32(p), s) || !m.WriteByte(uint32(p)+uint32(len(s)), 0) {
		panic(scriptFault{fmt.Errorf("QuickJS memory limit exceeded")})
	}
	return p
}

func (v *scriptVM) text(value uint64) string {
	n := v.call("qjs_alloc", 4)
	p := v.call("JS_ToCStringLen2", v.js, n, value, 0)
	size, ok := v.mod.Memory().ReadUint32Le(uint32(n))
	b, valid := v.mod.Memory().Read(uint32(p), size)
	if p == 0 || !ok || !valid {
		panic(scriptFault{fmt.Errorf("cannot read QuickJS string")})
	}
	s := string(b)
	v.call("JS_FreeCString", v.js, p)
	return s
}

func (v *scriptVM) free(value uint64) { v.call("JS_FreeValue", v.js, value) }

func (v *scriptVM) checked(value uint64) uint64 {
	if value == jsException {
		panic(scriptFault{fmt.Errorf("%s", v.text(v.call("JS_GetException", v.js)))})
	}
	return value
}

func (v *scriptVM) eval(src string, flags uint64) uint64 {
	p := v.cstring(src)
	result := v.call("JS_Eval", v.js, p, uint64(len(src)), v.file, flags)
	v.call("js_free", v.js, p)
	return result
}

func (v *scriptVM) invoke(fn uint64, args ...uint64) uint64 {
	p := v.call("qjs_alloc", uint64(8*len(args)))
	for i, arg := range args {
		v.mod.Memory().WriteUint64Le(uint32(p)+uint32(i*8), arg)
	}
	return v.checked(v.call("JS_Call", v.js, fn, jsUndefined, uint64(len(args)), p))
}

func (v *scriptVM) parseJSON(text string) uint64 {
	p := v.cstring(text)
	value := v.call("JS_ParseJSON", v.js, p, uint64(len(text)), v.file)
	v.call("js_free", v.js, p)
	return v.checked(value)
}
