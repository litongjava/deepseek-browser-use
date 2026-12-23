function installBindings(input, hostStep, suggest) {
  const handlers = new Map();
  let handling = false;
  const finish = reply => {
    if (!reply.ok) throw Object.assign(new Error(reply.message), {code: reply.code, step: reply.step});
    return reply.value;
  };
  const send = packet => JSON.parse(hostStep(JSON.stringify(packet)));
  const invoke = (kind, method, params) => {
    if (handling) throw new Error('Only route.fulfill/abort/continue may be called in a route callback');
    const frame = String(new Error().stack || '').split('\n').find(s => /^\s*at .*<input>:\d+/.test(s));
    const line = Number(/<input>:(\d+)/.exec(frame || '')?.[1]) - 2;
    let reply = send({kind,method,params,line:line>0 ? line : undefined});
    if (!reply.event) return finish(reply);
    return (async () => {
      let failure;
      while (reply.event) {
        handling = !reply.event.listener;
        let decision = {action:'abort'};
        try {
          const value = await handlers.get(reply.event.id)(reply.event.listener ? reply.event.value : reply.event.request);
          decision = reply.event.listener ? {} : value;
        }
        catch(e) { failure = e; }
        finally { handling = false; }
        reply = send({kind:'callback',params:decision});
      }
      if (failure) throw failure;
      return finish(reply);
    })();
  };
  const aliases = new Map();
  const missing = (key, names) => {
    key = String(key).slice(0, 80);
    const near = suggest(JSON.stringify({key,names:[...names]}));
    throw new Error(`Unknown browserUse member: ${key}; did you mean ${near}?`);
  };
  const run = (method, params = {}) => invoke('registry', aliases.get(method) ?? method, params);
  const api = Object.assign(Object.create(null), {args: input.args ?? {}, run,
    methods: () => input.schema, help: method => method == null ? input.declarations : method==='playwright' ? input.members :
      input.types[aliases.get(method) ?? missing(method, aliases.keys())],
    requests: filter => run('get_requests', typeof filter === 'string' ? {filter} : filter).data.requests,
    log: (...values) => invoke('log', 'browserUse.log', {values})});
  for (const {method} of input.schema) {
    const alias = method.replace(/_([a-z])/g, (_, c) => c.toUpperCase());
    aliases.set(method, method); aliases.set(alias, method);
    api[alias] = api[method] = params => run(method, params);
  }
  globalThis.browserUse = new Proxy(Object.freeze(api), {get: (target, key) =>
    key in target ? target[key] : missing(key, Object.keys(target))});
  installPlaywright(invoke, run, handlers);
}
