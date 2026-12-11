// Parse once before running anything. A syntax or runtime error must never replay a browser action.
await (async () => {
const rawInvoke = globalThis.java_invoke;
const encode = JSON.stringify, decode = JSON.parse;
const bridge = (name, ...args) => decode(rawInvoke('scriptHost', name, encode(args)));
delete globalThis.java_invoke;
delete globalThis.scriptHost;
const input = decode(bridge('input'));
try {
  installBindings({...defaultCatalog,...input}, json => bridge('step', json), json => bridge('suggest',json));
  let source = input.code;
  const program = acorn.parse(source, {ecmaVersion: 'latest', allowReturnOutsideFunction: true,
    allowAwaitOutsideFunction: true});
  const last = program.body.at(-1);
  if (last?.type === 'ExpressionStatement') {
    source = source.slice(0, last.start) + 'return (' + source.slice(last.expression.start, last.expression.end) + '\n);';
  }
  const AsyncFunction = (async () => {}).constructor;
  const result = await new AsyncFunction(source)();
  bridge('complete', encode({ok: true, result: result ?? null}));
} catch (error) {
  const frames=String(error?.stack || '').split('\n');
  const frame=frames.find(s=>/at .*?(?:<anonymous>|anonymous|AsyncFunction)/.test(s));
  bridge('complete', encode({ok: false, code: String(error?.code || 'SCRIPT_ERROR'),
    message: String(error?.message ?? error).slice(0, 600), frame: frame?.trim().slice(0,160), step: Number(error?.step) || 0}));
}
})();
