function installBindings(input, hostStep) {
  const handlers = new Map();
  let handling = false;
  const finish = reply => {
    if (!reply.ok) throw Object.assign(new Error(reply.message), {code: reply.code, step: reply.step});
    return reply.value;
  };
  const send = packet => JSON.parse(hostStep(JSON.stringify(packet)));
  const invoke = (kind, method, params) => {
    if (handling) throw new Error('Only route.fulfill/abort/continue may be called in a route callback');
    let reply = send({kind,method,params});
    if (!reply.event) return finish(reply);
    return (async () => {
      let failure;
      while (reply.event) {
        handling = true;
        let decision = {action:'abort'};
        try { decision = await handlers.get(reply.event.id)(reply.event.request); }
        catch(e) { failure = e; }
        finally { handling = false; }
        reply = send({kind:'callback',params:decision});
      }
      if (failure) throw failure;
      return finish(reply);
    })();
  };
  const aliases = new Map();
  const distance = (a, b) => {
    let prev = Array.from({length: b.length + 1}, (_, i) => i);
    for (let i = 0; i < a.length; i++) {
      const next = [i + 1];
      for (let j = 0; j < b.length; j++) next.push(Math.min(prev[j+1]+1, next[j]+1, prev[j]+(a[i] !== b[j])));
      prev = next;
    }
    return prev[b.length];
  };
  const missing = (key, names) => {
    key = String(key).slice(0, 80);
    const near = [...names].sort((a,b) => distance(key,a) - distance(key,b)).slice(0,3);
    throw new Error(`Unknown browserUse member: ${key}; did you mean ${near.join(', ')}?`);
  };
  const run = (method, params = {}) => invoke('registry', aliases.get(method) ?? method, params);
  const api = Object.assign(Object.create(null), {args: input.args ?? {}, run,
    methods: () => input.schema, help: method => method == null ? input.declarations :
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
