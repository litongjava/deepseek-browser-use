// Evaluated once per VM. Only dsb is public; the Go event loop holds the
// returned function and passes backend replies as data, never as source code.
(args => {
  const queue = [];
  let current;
  const request = (kind, method, params) => new Promise((resolve, reject) => {
    const json = JSON.stringify({kind, method, params});
    queue.push({json, resolve, reject});
  });
  const run = (method, params = {}) => request('run', method, params);
  globalThis.dsb = Object.freeze({
    args: Object.freeze(args),
    run,
    state: opts => run('get_browser_state', {
      highlight: false, screenshot: false, includeElements: true, ...opts
    }),
    js: async code => (await run('execute_js', {body: code})).data?.result ?? null,
    sleep: ms => request('sleep', '', {ms}),
    log: (...values) => console.log(...values.map(v => typeof v === 'string' ? v : JSON.stringify(v)))
  });
  return function exchange(reply) {
    if (arguments.length) {
      if (reply.error) {
        const {code, message, step} = reply.error;
        current.reject(Object.assign(new Error(message), {code, step, name: `${code} (step ${step})`}));
      } else {
        current.resolve(reply.value);
      }
      current = undefined;
    } else {
      current = queue.shift();
      return current?.json;
    }
  };
})
