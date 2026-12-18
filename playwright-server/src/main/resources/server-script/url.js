// URL and URLSearchParams for scripts. Scripts use them to check origins before filling credentials,
// so a host this parser does not fully understand is an error, never a guess.
(() => {
const PORTS = {'http:': '80', 'https:': '443', 'ws:': '80', 'wss:': '443', 'ftp:': '21'};
const special = protocol => Object.hasOwn(PORTS, protocol);
const invalid = text => new TypeError(`Invalid URL: ${String(text).slice(0, 80)}`);
const escape = (text, unsafe) => text.replace(unsafe, c => {
  try { return encodeURIComponent(c).replace(/^['"<>`{}]$/, x => '%' + x.charCodeAt(0).toString(16).toUpperCase()); }
  catch { return '%EF%BF%BD'; }
});
const PATH = /[\uD800-\uDBFF][\uDC00-\uDFFF]|[\u0000-\u0020"<>`{}^\u007F-\uFFFF]/g;
const QUERY = /[\uD800-\uDBFF][\uDC00-\uDFFF]|[\u0000-\u0020"<>'\u007F-\uFFFF]/g;
const HASH = /[\uD800-\uDBFF][\uDC00-\uDFFF]|[\u0000-\u0020"<>`\u007F-\uFFFF]/g;

const hostname = (text, source) => {
  const host = text.toLowerCase();
  if (/^\[[0-9a-f:.]+\]$/.test(host)) return host;
  if (!/^[a-z0-9_-]+(\.[a-z0-9_-]+)*\.?$/.test(host)) throw invalid(source);
  const labels = host.replace(/\.$/, '').split('.');
  if (/^(\d+|0x[0-9a-f]*)$/.test(labels.at(-1))
      && !(labels.length === 4 && labels.every(n => /^(0|[1-9]\d{0,2})$/.test(n) && Number(n) < 256))) throw invalid(source);
  return host;
};
const normalize = path => {
  const out = [], parts = path.split('/').slice(1);
  parts.forEach((part, i) => {
    const plain = part.replace(/%2e/gi, '.'), last = i === parts.length - 1;
    if (plain === '..') { out.pop(); if (last) out.push(''); }
    else if (plain === '.') { if (last) out.push(''); }
    else out.push(part);
  });
  return '/' + out.join('/');
};
const parse = (input, base) => {
  let text = String(input).replace(/^[\u0000-\u0020]+|[\u0000-\u0020]+$/g, '').replace(/[\t\n\r]/g, '');
  const scheme = /^([a-z][a-z0-9+.-]*):/i.exec(text);
  const protocol = scheme ? scheme[0].toLowerCase() : base?.protocol;
  if (!protocol) throw invalid(input);
  const cut = text.indexOf('#'), hash = cut < 0 ? '' : text.slice(cut + 1);
  if (cut >= 0) text = text.slice(0, cut);
  const mark = text.indexOf('?'), query = mark < 0 ? null : text.slice(mark + 1);
  if (mark >= 0) text = text.slice(0, mark);
  if (scheme) text = text.slice(scheme[0].length);
  const url = {protocol, username: '', password: '', hostname: '', port: '', pathname: '', search: query ? '?' + escape(query, QUERY) : '',
    hash: hash ? '#' + escape(hash, HASH) : '', opaque: false};
  if (special(protocol)) text = text.replace(/\\/g, '/');
  if (scheme && special(protocol)) {
    if (!text.startsWith('//')) throw invalid(input);
    text = '//' + text.replace(/^\/+/, '');
  } else if (scheme && !text.startsWith('/')) {
    return {...url, opaque: true, pathname: text.replace(/[\u0000-\u001F\u007F-\uFFFF]/g, encodeURIComponent)};
  }
  if (!scheme && base.opaque) throw invalid(input);
  if (text.startsWith('//')) {
    const end = text.indexOf('/', 2), authority = text.slice(2, end < 0 ? undefined : end);
    text = end < 0 ? '' : text.slice(end);
    const at = authority.lastIndexOf('@');
    if (at >= 0) {
      const user = authority.slice(0, at), colon = user.indexOf(':');
      const encode = part => part.replace(/%(?![0-9a-f]{2})|[^%A-Za-z0-9._~!$&'()*+,-]/gi, c => encodeURIComponent(c));
      url.username = encode(colon < 0 ? user : user.slice(0, colon));
      url.password = colon < 0 ? '' : encode(user.slice(colon + 1));
    }
    const found = /^(\[[^\]]*\]|[^:]*)(?::(\d*))?$/.exec(authority.slice(at + 1));
    if (!found || Number(found[2] || 0) > 65535) throw invalid(input);
    if (found[1] || protocol !== 'file:') url.hostname = hostname(found[1], input);
    url.port = found[2] ? String(Number(found[2])) : '';
    if (url.port === PORTS[protocol]) url.port = '';
    url.pathname = normalize(escape(text || '/', PATH));
    return url;
  }
  if (scheme) return {...url, pathname: normalize(escape(text, PATH))};
  Object.assign(url, {username: base.username, password: base.password, hostname: base.hostname, port: base.port});
  if (!text) return {...url, pathname: base.pathname, search: query === null ? base.search : url.search};
  const full = text.startsWith('/') ? text : base.pathname.replace(/[^/]*$/, '') + text;
  return {...url, pathname: normalize(escape(full, PATH))};
};

const decode = text => {
  const spaced = text.replace(/\+/g, ' ');
  try { return decodeURIComponent(spaced); }
  catch { return spaced.replace(/(%[0-9a-f]{2})+/gi, run => { try { return decodeURIComponent(run); } catch { return '\uFFFD'; } }); }
};
const encode = text => encodeURIComponent(text).replace(/[!'()~]/g, c => '%' + c.charCodeAt(0).toString(16).toUpperCase()).replace(/%20/g, '+');

class URLSearchParams {
  #pairs = [];
  #changed = () => {};
  constructor(init = '', changed) {
    if (typeof changed === 'function') this.#changed = changed;
    if (init && typeof init === 'object') {
      const pairs = typeof init[Symbol.iterator] === 'function' ? [...init] : Object.entries(init);
      this.#pairs = pairs.map(pair => {
        const [key, value, ...rest] = pair;
        if (value === undefined || rest.length) throw new TypeError('Each query pair must be a [name, value] tuple');
        return [String(key), String(value)];
      });
    } else {
      this.#pairs = String(init).replace(/^\?/, '').split('&').filter(Boolean).map(part => {
        const at = part.indexOf('=');
        return at < 0 ? [decode(part), ''] : [decode(part.slice(0, at)), decode(part.slice(at + 1))];
      });
    }
  }
  get size() { return this.#pairs.length; }
  get(name) { return this.#pairs.find(([key]) => key === String(name))?.[1] ?? null; }
  getAll(name) { return this.#pairs.filter(([key]) => key === String(name)).map(([, value]) => value); }
  has(name, value) { return this.#pairs.some(([k, v]) => k === String(name) && (value === undefined || v === String(value))); }
  append(name, value) { this.#pairs.push([String(name), String(value)]); this.#changed(this.toString()); }
  delete(name, value) {
    this.#pairs = this.#pairs.filter(([k, v]) => k !== String(name) || (value !== undefined && v !== String(value)));
    this.#changed(this.toString());
  }
  set(name, value) {
    const at = this.#pairs.findIndex(([key]) => key === String(name));
    if (at < 0) return this.append(name, value);
    this.#pairs = this.#pairs.filter(([key], i) => i <= at || key !== String(name));
    this.#pairs[at] = [String(name), String(value)];
    this.#changed(this.toString());
  }
  sort() { this.#pairs.sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0); this.#changed(this.toString()); }
  forEach(fn, self) { for (const [key, value] of this) fn.call(self, value, key, this); }
  *entries() { for (const pair of this.#pairs) yield [...pair]; }
  *keys() { for (const [key] of this.#pairs) yield key; }
  *values() { for (const [, value] of this.#pairs) yield value; }
  [Symbol.iterator]() { return this.entries(); }
  toString() { return this.#pairs.map(([key, value]) => `${encode(key)}=${encode(value)}`).join('&'); }
}

class URL {
  #url;
  #query;
  constructor(input, base) { this.#set(parse(input, base === undefined ? undefined : parse(base))); }
  static canParse(input, base) { try { return !!new URL(input, base); } catch { return false; } }
  #set(url) {
    this.#url = url;
    this.#query = new URLSearchParams(url.search, text => { this.#url.search = text && '?' + text; });
  }
  get protocol() { return this.#url.protocol; }
  get username() { return this.#url.username; }
  get password() { return this.#url.password; }
  get hostname() { return this.#url.hostname; }
  get port() { return this.#url.port; }
  get host() { return this.hostname + (this.port && ':' + this.port); }
  get origin() { return special(this.protocol) ? `${this.protocol}//${this.host}` : 'null'; }
  get pathname() { return this.#url.pathname; }
  set pathname(path) {
    if (this.#url.opaque) return;
    const text = String(path).replace(/[?#]/g, encodeURIComponent);
    this.#url.pathname = normalize(escape(text.startsWith('/') ? text : '/' + text, PATH));
  }
  get search() { return this.#url.search; }
  set search(text) {
    const query = String(text).replace(/^\?/, '').replace(/#/g, '%23');
    this.#set({...this.#url, search: query && '?' + escape(query, QUERY)});
  }
  get searchParams() { return this.#query; }
  get hash() { return this.#url.hash; }
  set hash(text) { const hash = String(text).replace(/^#/, ''); this.#url.hash = hash && '#' + escape(hash, HASH); }
  get href() {
    const u = this.#url, user = u.username || u.password ? u.username + (u.password && ':' + u.password) + '@' : '';
    const authority = u.hostname || u.protocol === 'file:' ? `//${user}${this.host}` : '';
    return u.protocol + authority + u.pathname + u.search + u.hash;
  }
  set href(text) { this.#set(parse(text)); }
  toString() { return this.href; }
  toJSON() { return this.href; }
}
for (const name of ['protocol', 'username', 'password', 'hostname', 'port', 'host', 'origin']) {
  const {get} = Object.getOwnPropertyDescriptor(URL.prototype, name);
  Object.defineProperty(URL.prototype, name, {get, set() { throw Error(`URL.${name} is read-only in scripts; build a new URL instead`); }});
}
for (const [name, value] of Object.entries({URL, URLSearchParams})) {
  Object.defineProperty(globalThis, name, {value, writable: true, configurable: true});
}
})();
