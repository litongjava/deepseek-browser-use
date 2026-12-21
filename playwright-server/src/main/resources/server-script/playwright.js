function installPlaywright(invoke, run, handlers) {
  const refs = new WeakMap(), listeners = new Map();
  let serial = 0;
  const strict = (kind, obj) => new Proxy(obj, {get(target, key) {
    if (key === 'then' || typeof key === 'symbol') return undefined;
    if (Object.hasOwn(target,key)) return target[key];
    throw Error(`Unknown ${kind} member: ${key}`);
  }});
  const encode = v => {
    if (refs.has(v)) return refs.get(v);
    if (typeof v === 'function') return String(v);
    if (v instanceof RegExp) {
      if (/[^ims]/.test(v.flags)) throw Error('Playwright RegExp supports flags i, m and s');
      return {$regex:v.source, flags:v.flags};
    }
    if (Array.isArray(v) || ArrayBuffer.isView(v)) return Array.from(v,encode);
    if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k,x])=>[k,encode(x)]));
    return v;
  };
  const decode = v => Array.isArray(v) ? v.map(decode) : v?.$map ? Object.fromEntries(Object.entries(v.$map).map(([k,x])=>[k,decode(x)])) : v?.$pw ? wrap(v.kind,v.$pw) : v?.$void ? undefined : v;
  const result = v => v instanceof Promise ? v.then(decode) : decode(v);
  function wrap(kind,id=0,negated=false) {
    const extras = Object.create(null);
    const call = (name,args) => result(invoke('playwright',kind+(negated?'.not.':'.')+name,{id,args:encode(args)}));
    const proxy = new Proxy(extras,{get(target,key) {
      if (key==='then' || typeof key==='symbol') return undefined;
      if (key==='toJSON') return () => ({kind,handle:id});
      if (kind==='expect' && key==='not') return wrap(kind,id,!negated);
      if (Object.hasOwn(target,key)) return target[key];
      if (['keyboard','mouse','touchscreen','clock','request'].includes(key) && (kind==='page'||kind==='context')) {
        if ((key==='keyboard'||key==='mouse') && !id) return wrap(key);
        return call(key,[]);
      }
      return (...args) => call(key,args);
    }});
    refs.set(proxy,{$pw:id,kind});
    if (kind==='context') extras.waitForEvent=()=>{
      throw Error("Use const pending = page.waitForEvent('popup'); await trigger(); const popup = await pending; context events are shared");
    };
    if (kind==='page') {
      extras.waitForEvent=(event, options={})=>{
        if (event!=='popup' || !options || typeof options!=='object' || Object.keys(options).some(k=>k!=='timeout')) {
          throw Error("Use page.waitForEvent('popup', {timeout: 5000}) before the click");
        }
        const watch=call('waitForEvent',[{timeout:options.timeout}]);
        let promise;
        const wait=async()=>call('waitForEvent',[{watch:await watch}]);
        return {then:(ok,fail)=>(promise ??= wait()).then(ok,fail)};
      };
      const routes=new Map();
      extras.route=(pattern,fn) => {
        if (!(typeof pattern==='string' || pattern instanceof RegExp) || typeof fn!=='function') throw Error('Expected a URL glob or RegExp and route handler');
        const key='route'+(++serial);
        handlers.set(key,raw => { const route=decode(raw); return fn(route,route.request()); });
        routes.set(key,{pattern,fn}); call('route',[pattern,key]);
      };
      extras.unroute=(pattern,fn) => {
        for (const [key,r] of routes) if ((r.pattern===pattern || (pattern instanceof RegExp && r.pattern instanceof RegExp && String(r.pattern)===String(pattern))) && (!fn || fn===r.fn)) {
          call('unroute',[pattern,key]); handlers.delete(key); routes.delete(key);
        }
      };
      for (const op of ['on','once','off']) extras[op] = (event,fn) => {
        if (typeof fn!=='function') throw Error('Event handler must be a function');
        if (op==='off') {
          for (const [key,sub] of listeners) if (sub.id===id && sub.event===event && sub.fn===fn) {
            call(op,[event,key]); listeners.delete(key); handlers.delete(key);
          }
        } else {
          const key='event'+(++serial);
          handlers.set(key, raw => {
            if (op==='once') { listeners.delete(key); handlers.delete(key); }
            return fn(decode(raw));
          });
          listeners.set(key,{id,event,fn}); call(op,[event,key]);
        }
        return proxy;
      };
      installNetwork(extras,id,(op,params)=>invoke('network',op,params),decode);
    }
    if (kind==='route') extras.fulfill=(o={}) => {
      const {json,...opts}=o;
      if (json!==undefined) { opts.body=JSON.stringify(json); opts.contentType ??= 'application/json'; }
      return call('fulfill',[opts]);
    };
    return proxy;
  }
  globalThis.context = wrap('context');
  globalThis.page = wrap('page');
  globalThis.expect = target => {
    const ref=refs.get(target);
    if (!ref || !['page','locator'].includes(ref.kind)) throw Error('expect requires a locator or page');
    return wrap('expect',ref.$pw);
  };
}
