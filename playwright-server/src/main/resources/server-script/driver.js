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
const fail = error => {
  const frames=String(error?.stack || '').split('\n');
  const frame=frames.find(s=>/^\s*at .*<input>:\d+/.test(s));
  const message=String(error?.message ?? error);
  // Facts about the script text alone. They stay available when a sensitive script hides its message.
  const type=[SyntaxError,ReferenceError,TypeError,RangeError].find(kind => error instanceof kind)?.name || 'Error';
  // AsyncFunction puts two header lines before the script; the parser reports its own line. The engine
  // reports line 1 when it does not know the line, which then falls outside the script.
  const line=error?.loc?.line || Number(/<input>:(\d+)/.exec(frame || '')?.[1])-2;
  const spelled=name => name && input.code.includes(name) ? name : undefined;
  const missing=spelled(type==='ReferenceError' ? /^'?([\w$]+)'? is not defined$/.exec(message)?.[1] : undefined);
  const property=spelled(type==='TypeError' ? /^cannot read property '([\w$]+)' of (?:undefined|null)$/.exec(message)?.[1] : undefined);
  const lines=String(input.code).split('\n');
  complete({ok: false, code: String(error?.code || 'SCRIPT_ERROR'),
    message: message.slice(0, 600), frame: frame?.trim().slice(0,160), step: Number(error?.step) || 0,
    cause: {type, line: line>=1 && line<=lines.length ? line : undefined, missing, property}});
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
for (const [key,expr] of Object.entries({location:'location.href',document:'document.title',window:'window.innerWidth',
    navigator:'navigator.userAgent',localStorage:'localStorage.length',sessionStorage:'sessionStorage.length',
    history:'history.length',screen:'screen.width'})) {
  const hint=()=>{ throw Error(`${key} is a page global; use await page.evaluate(() => ${expr})`); };
  Object.defineProperty(globalThis,key,{get:hint,set:hint});
}
const syntax = {ecmaVersion: 'latest', allowReturnOutsideFunction: true, allowAwaitOutsideFunction: true};
// Server calls return plain values and throw at once, so `page.click(x).catch(f)` would fail on the
// value. Make each call followed by then/catch/finally a real Promise. Page code is left alone.
const settleCalls = source => {
  const edits = [];
  const has = (node, type) => !!node && typeof node === 'object' && (node.type === type || Object.values(node).some(v => has(v, type)));
  const visit = node => {
    if (!node || typeof node !== 'object') return;
    if (Array.isArray(node)) return node.forEach(visit);
    if (node.type === 'CallExpression') {
      const callee = node.callee, name = callee.type === 'MemberExpression' && !callee.computed ? callee.property.name : '';
      if (/^(then|catch|finally)$/.test(name) && callee.object.type === 'CallExpression' && !has(callee.object, 'YieldExpression')) {
        edits.push([callee.object.start, '(async()=>'], [callee.object.end, ')()']);
      }
      if (/^(evaluate|evaluateAll|evaluateHandle|waitForFunction|addInitScript|\$eval|\$\$eval)$/.test(name)) return visit(callee);
    }
    Object.values(node).forEach(visit);
  };
  visit(acorn.parse(source, syntax).body);
  edits.sort((a, b) => b[0] - a[0]);
  for (const [at, text] of edits) source = source.slice(0, at) + text + source.slice(at);
  return source;
};
try {
  installBindings({...defaultCatalog,...input}, json => bridge('step', json), json => bridge('suggest',json));
  let source = settleCalls(input.code);
  const program = acorn.parse(source, syntax);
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
