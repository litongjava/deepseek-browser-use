function installNetwork(page,pageId,call,decode) {
  const req = raw => decode(raw.ref);
  const resp = raw => {
    let body;
    const text = () => body ??= call('body',{id:raw.id});
    const target=decode(raw.ref);
    return new Proxy(target,{get:(t,k)=>k==='text'?text:k==='json'?()=>JSON.parse(text()):t[k]});
  };
  const match = (pattern,url) => {
    if (pattern instanceof RegExp) return pattern.test(url);
    const escaped=String(pattern).replace(/[.+?^${}()|[\]\\]/g,'\\$&');
    return new RegExp('^'+escaped.replace(/\*\*|\*/g, s=>s==='**'?'.*':'[^/]*')+'$').test(url);
  };
  for (const [name,response] of [['waitForRequest',false],['waitForResponse',true]]) {
    page[name] = (test,options={}) => {
      // Subscribe before returning: Promise.all([waitForResponse(...), locator.click()]) must not miss the event.
      const id=call('begin',{response,page:pageId}), deadline=Date.now()+(options.timeout ?? 30000);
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
}
