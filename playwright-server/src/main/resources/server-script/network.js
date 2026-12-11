function installNetwork(page,strict,call,handlers) {
  const req = raw => strict('request', {url:()=>raw.url, headers:()=>raw.headers, method:()=>raw.method, resourceType:()=>raw.resourceType});
  const resp = raw => {
    let body;
    const text = () => body ??= call('body',{id:raw.id});
    return strict('response',{url:()=>raw.url, headers:()=>raw.headers, status:()=>raw.status,
      ok:()=>raw.status>=200 && raw.status<300, request:()=>req(raw.request), text, json:()=>JSON.parse(text())});
  };
  const match = (pattern,url) => {
    if (pattern instanceof RegExp) return pattern.test(url);
    const escaped=String(pattern).replace(/[.+?^${}()|[\]\\]/g,'\\$&');
    return new RegExp('^'+escaped.replace(/\*\*|\*/g, s=>s==='**'?'.*':'[^/]*')+'$').test(url);
  };
  for (const [name,response] of [['waitForRequest',false],['waitForResponse',true]]) {
    page[name] = (test,options={}) => {
      // Subscribe before returning: Promise.all([waitForResponse(...), locator.click()]) must not miss the event.
      const id=call('begin',{response}), deadline=Date.now()+(options.timeout ?? 30000);
      let promise;
      const wait = async () => {
        try {
          for (;;) {
            const events=await call('next',{id,timeout:Math.max(0,deadline-Date.now())});
            for (const raw of events) {
              const item=response?resp(raw):req(raw);
              if (typeof test==='function'? await test(item):match(test,raw.url)) return item;
            }
          }
        } finally {call('end',{id});}
      };
      return {then:(ok,fail)=>(promise ??= wait()).then(ok,fail)};
    };
  }
  let serial=0;const rules=new Map();
  page.route = (pattern,handler) => {
    if (typeof pattern!=='string'||typeof handler!=='function') throw Error('page.route requires a URL glob and handler');
    const id=++serial;
    handlers.set(id,async raw=>{
      let decision;
      const decide=d=>{if(decision) throw Error('Route already handled'); decision=d;};
      const route=strict('route',{request:()=>req(raw),fulfill:({body,contentType,status,headers,json}={})=>decide({action:'fulfill',
        body:json===undefined?(body??''):JSON.stringify(json),contentType:contentType??(json===undefined?undefined:'application/json'),status,headers}),
        abort:()=>decide({action:'abort'}),continue:(options)=>{if(options&&Object.keys(options).length)throw Error('Unsupported Playwright API: route.continue overrides');decide({action:'continue'});}});
      await handler(route,req(raw)); if (!decision) throw Error('Route callback must fulfill, abort or continue'); return decision;
    });
    rules.set(id,{pattern,handler}); return call('route',{pattern,id});
  };
  page.unroute=(pattern,handler)=>{
    for(const [id,r] of rules) if(r.pattern===pattern && (!handler||handler===r.handler)) {
      call('unroute',{id});handlers.delete(id);rules.delete(id);
    }
  };
}
