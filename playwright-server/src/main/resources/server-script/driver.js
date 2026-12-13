// Parse once before running anything. A syntax or runtime error must never replay a browser action.
await (async () => {
const rawInvoke = globalThis.java_invoke;
const encode = JSON.stringify, decode = JSON.parse;
const bridge = (name, ...args) => decode(rawInvoke('scriptHost', name, encode(args)));
delete globalThis.java_invoke;
delete globalThis.scriptHost;
const input = decode(bridge('input'));
const timers = new Map(), now = Date.now;
let serial = 0, done = false;
const complete = value => {
  if (done) return;
  const json = encode(value);
  done = true;
  timers.clear();
  bridge('complete', json);
};
// A script can catch a bridge error and copy its public code and step onto an unrelated error.
const callFailures = new WeakMap();
const failedCallStep = callFailures.get.bind(callFailures);
const fail = error => {
  const frames=String(error?.stack || '').split('\n');
  const frame=frames.find(s=>/^\s*at .*<input>:\d+/.test(s));
  complete({ok: false, code: String(error?.code || 'SCRIPT_ERROR'), callStep: failedCallStep(error),
    message: String(error?.message ?? error).slice(0, 600), frame: frame?.trim().slice(0,160), step: Number(error?.step) || 0});
};
globalThis.setTimeout = (fn, delay=0, ...args) => {
  if (typeof fn !== 'function' || !Number.isFinite(Number(delay))) throw Error('setTimeout requires a function and a finite delay in ms');
  if (timers.size>=1024) throw Error('Too many pending timers');
  timers.set(++serial, {fn, args, at:now()+Math.max(0, Math.trunc(delay))});
  return serial;
};
globalThis.clearTimeout = id => { timers.delete(id); };
Object.defineProperty(globalThis, '__dsbTimerTick', {value: () => {
  try {
    let next, id;
    for (const [key,t] of timers) if (!next || t.at<next.at) { next=t; id=key; }
    if (!next) throw Error('Unsettled script Promise');
    timers.delete(id);
    const delay=Math.max(0,next.at-now());
    if (delay>900000 || bridge('timer',String(delay))!=='ready') throw Error('setTimeout exceeds remaining script timeout or was cancelled');
    Promise.resolve(next.fn(...next.args)).catch(fail);
  } catch (error) { fail(error); }
}});
for (const [key,expr] of Object.entries({location:'location.href',document:'document.title',window:'window.innerWidth'})) {
  const hint=()=>{ throw Error(`${key} is a page global; use await page.evaluate(() => ${expr})`); };
  Object.defineProperty(globalThis,key,{get:hint,set:hint});
}
try {
  installBindings({...defaultCatalog,...input}, json => bridge('step', json), json => bridge('suggest',json),
    callFailures.set.bind(callFailures));
  let source = input.code;
  const program = acorn.parse(source, {ecmaVersion: 'latest', allowReturnOutsideFunction: true,
    allowAwaitOutsideFunction: true});
  const last = program.body.at(-1);
  if (last?.type === 'ExpressionStatement') {
    source = source.slice(0, last.start) + 'return (' + source.slice(last.expression.start, last.expression.end) + '\n);';
  }
  const AsyncFunction = (async () => {}).constructor;
  const result = await new AsyncFunction(source)();
  complete({ok: true, result: result ?? null});
} catch (error) {
  fail(error);
}
})();
