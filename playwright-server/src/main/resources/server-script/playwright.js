function installPlaywright(invoke, run, handlers) {
  const strict = (kind, obj) => new Proxy(obj, {get(target, key) {
    if (key === 'then' || typeof key === 'symbol') return undefined;
    if (Object.hasOwn(target, key)) return target[key];
    throw new Error(`Unsupported Playwright API: ${kind}.${key}; supported: ${Object.keys(target).join(', ')}`);
  }});
  const call = (method, args, chain = []) => invoke('playwright', method, {args, chain});
  const chains = new WeakMap();
  const factories = (chain) => Object.fromEntries(
    'locator getByRole getByText getByLabel getByPlaceholder getByTestId frameLocator'.split(' ')
      .map(name => [name, (...args) => locator([...chain, {name,args}])]));
  function locator(chain) {
    const obj = factories(chain);
    for (const name of ['first','last','nth','filter']) obj[name] = (...args) => {
      if (name === 'filter') {
        const [o] = args;
        args = [{...o, has: o.has && chains.get(o.has), hasNot: o.hasNot && chains.get(o.hasNot)}];
      }
      return locator([...chain, {name,args}]);
    };
    for (const name of ('click dblclick fill type press check uncheck selectOption hover textContent innerText '+
        'inputValue getAttribute isVisible isEnabled count waitFor').split(' ')) {
      obj[name] = (...args) => call('locator.'+name,args,chain);
    }
    obj.all = () => Array.from({length: obj.count()}, (_,i) => obj.nth(i));
    const proxy = strict('locator', obj);
    chains.set(proxy, chain);
    return proxy;
  }
  const obj = factories([]);
  for (const name of 'goto reload goBack waitForURL waitForLoadState title url content screenshot'.split(' ')) {
    obj[name] = (...args) => call('page.'+name,args);
  }
  obj.evaluate = (fn,...args) => call('page.evaluate',[String(fn), ...args]);
  for (const [group,names] of [['keyboard','press type insertText down up'], ['mouse','click dblclick down up move wheel']]) {
    obj[group] = strict(group,Object.fromEntries(names.split(' ').map(name =>
      [name,(...args) => call(group+'.'+name,args)])));
  }
  globalThis.context = strict('context',{grantPermissions: (permissions,{origin}={}) => run('grant_permissions',{permissions,origin})});
  obj.context = () => context;
  installNetwork(obj,strict,(op,params)=>invoke('network',op,params),handlers);
  globalThis.page = strict('page',obj);
  globalThis.expect = target => {
    const chain = chains.get(target);
    if (!chain && target !== page) throw new Error('expect requires a locator or page');
    const names = chain ? 'toBeVisible toBeHidden toHaveText toContainText toHaveValue toHaveCount' : 'toHaveURL toHaveTitle';
    return strict('expect',Object.fromEntries(names.split(' ').map(name => [name,(...args) => call('expect.'+name,args,chain)])));
  };
}
