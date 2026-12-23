package nexus.io.ai.browser.script;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import com.alibaba.fastjson2.*;
import com.microsoft.playwright.*;
import com.microsoft.playwright.assertions.*;
import nexus.io.ai.browser.service.ActionProbe;
import java.util.*;
import java.util.function.*;

/** A handle table lives exactly as long as one script. The root follows the task's active tab. */
public final class PlaywrightCall {
  private final Supplier<Page> current;
  private final Predicate<Page> owns;
  private final Supplier<Page> opener;
  private final long task;
  private final LongSupplier remainingMs;
  private final Set<Page> explicitDefaults=Collections.newSetFromMap(new IdentityHashMap<>());
  // Playwright otherwise inherits 30s. Leave room for slow SPA hydration without changing page-wide waits.
  static final int ACTION_MS=6500;
  private final List<JSONObject> artifacts = new ArrayList<>();
  public List<JSONObject> artifacts() { return List.copyOf(artifacts); }
  private final Deque<JSONObject> images = new ArrayDeque<>();
  private boolean attachImages;
  boolean temporaryScreenshots;
  public void screenshotOptions(boolean temporary, boolean attach) {
    temporaryScreenshots=temporary;
    attachImages=attach;
  }
  public List<JSONObject> images() { return List.copyOf(images); }
  void image(byte[] bytes,String type,String digest) {
    if (!attachImages || bytes.length==0 || bytes.length>4*1024*1024) { return; }
    if (images.size()==2) { images.removeFirst(); }
    images.addLast(JSONObject.of("mimeType","image/"+type,"size",bytes.length,"sha256",digest,
        "data",Base64.getEncoder().encodeToString(bytes)));
  }
  private final List<Object> handles = new ArrayList<>();
  private final IdentityHashMap<Object,Integer> ids = new IdentityHashMap<>();
  private final IdentityHashMap<Object,Object> locatorFrames = new IdentityHashMap<>();
  private final IdentityHashMap<Page,Double> readTimeouts = new IdentityHashMap<>();
  private final Set<Object> decisions=Collections.newSetFromMap(new IdentityHashMap<>());
  void finishCallback(Object value) {
    if (decisions.remove(value)) { return; }
    if (value instanceof Dialog d) { d.dismiss(); }
    if (value instanceof Route r) { r.abort(); throw new IllegalArgumentException("Route callback did not provide a decision"); }
  }
  void dispatched(Object target,String method) {
    if (target instanceof Route && Set.of("fulfill","resume","abort","fallback").contains(method) || target instanceof Dialog && Set.of("accept","dismiss").contains(method)) {
      decisions.add(target);
    }
  }
  public PlaywrightCall(Supplier<Page> current, Predicate<Page> owns, Supplier<Page> opener, long task, LongSupplier remainingMs) {
    this.current=current; this.owns=owns; this.opener=opener; this.task=task; this.remainingMs=remainingMs;
  }
  private Class<?> api(Object obj) {
    return PlaywrightSurface.APIS.stream().filter(c -> c.isInstance(obj)).findFirst().orElse(null);
  }
  Object handle(int id) {
    if (id < 1 || id > handles.size()) { throw new IllegalArgumentException("Expired script handle"); }
    return handles.get(id-1);
  }
  JSONObject ref(Object obj) {
    if (obj instanceof Page p && !owns.test(p)) { throw new IllegalArgumentException("Page belongs to another task"); }
    int id = ids.computeIfAbsent(obj,k -> {
      if (handles.size() >= 4096) { throw new IllegalStateException("Script handle limit exceeded"); }
      handles.add(k); return handles.size();
    });
    return JSONObject.of("$pw",id,"kind",PlaywrightSurface.group(api(obj)));
  }
  private Object pack(Object value) {
    if (value instanceof List<?> list) { return list.stream().map(this::pack).toList(); }
    if (value instanceof Map<?,?> map) {
      JSONObject entries=new JSONObject(); map.forEach((key,v)->entries.put(key.toString(),pack(v)));
      return JSONObject.of("$map",entries);
    }
    if (value==Void.TYPE) { return JSONObject.of("$void",true); }
    if (api(value) != null) { return ref(value); }
    return value;
  }
  public Object receiver(String group,int id) {
    if (id != 0) { return handle(id); }
    Page page=current.get();
    return switch(group) {
      case "context" -> page.context(); case "keyboard" -> page.keyboard(); case "mouse" -> page.mouse(); default -> page;
    };
  }
  private Object assertion(Object receiver, String name, JSONArray args) {
    boolean negated = name.startsWith("not.");
    String matcher = negated ? name.substring(4) : name;
    if (!PlaywrightSurface.NAMES.get("expect").contains(matcher)) {
      throw new IllegalArgumentException("expect."+name+" is not supported; supported: "
          +String.join(", ",PlaywrightSurface.NAMES.get("expect")));
    }
    if (PlaywrightSurface.PAGE_EXPECT.containsKey(matcher)) {
      if (!(receiver instanceof Page page)) {
        throw new IllegalArgumentException("expect."+name+" requires a Page, received Locator");
      }
      PageAssertions assertions = assertThat(page);
      return pack(PlaywrightArguments.invoke(this,negated ? assertions.not() : assertions,
          PageAssertions.class,PlaywrightSurface.PAGE_EXPECT.get(matcher),args));
    }
    if (!(receiver instanceof Locator locator)) {
      throw new IllegalArgumentException("expect."+name+" requires a Locator, received Page");
    }
    // Java only accepts name + value. A present attribute may have an empty value.
    if (matcher.equals("toHaveAttribute") && (args.size()==1 || args.size()==2
        && args.get(1) instanceof JSONObject options && !options.containsKey("$regex"))) {
      args=new JSONArray(args);
      args.add(1,JSONObject.of("$regex",".*","flags",""));
    }
    LocatorAssertions assertions = assertThat(locator);
    return pack(PlaywrightArguments.invoke(this,negated ? assertions.not() : assertions,
        LocatorAssertions.class,PlaywrightSurface.LOCATOR_EXPECT.get(matcher),args));
  }
  public Object execute(String method, JSONObject params) {
    return execute(method,params,() -> {});
  }

  // Only fixed observations and locator builders bypass dispatch. Never infer purity from JavaScript.
  private static final Set<String> READS = Set.of("locator","frameLocator","getByRole","getByText","getByLabel",
      "getByAltText","getByPlaceholder","getByTestId","getByTitle","first","last","nth","filter","and","or","all",
      "count","innerText","innerHTML","textContent","allInnerTexts","allTextContents","inputValue","getAttribute",
      "isVisible","isHidden","isChecked","isDisabled","isEditable","isEnabled","boundingBox","ariaSnapshot",
      "url","title","content","isClosed","frames","mainFrame","frame","context","waitFor","waitForSelector",
      "waitForLoadState","waitForURL","waitForTimeout");

  public Object execute(String method, JSONObject params, Runnable dispatch) {
    String[] parts = method.split("\\.",2);
    String group=parts[0], name=parts[1];
    Object receiver=receiver(group,params.getIntValue("id"));
    Class<?> api=api(receiver);
    JSONArray args=params.getJSONArray("args");
    if (group.equals("expect")) { return assertion(receiver,name,args); }
    if (api == null || !PlaywrightSurface.group(api).equals(group)) { throw new IllegalArgumentException("Incorrect script receiver: "+group); }
    if (!PlaywrightSurface.scopeAllows(api,name)) { throw new IllegalArgumentException(method+" affects the shared browser outside this task; use task lifecycle commands"); }
    if (!PlaywrightSurface.NAMES.get(group).contains(name)) { throw new IllegalArgumentException("Unknown Playwright member: "+method); }
    if (receiver instanceof BrowserContext ctx && name.equals("pages")) { return pack(ctx.pages().stream().filter(owns).toList()); }
    if (receiver instanceof BrowserContext && name.equals("newPage")) {
      if (!args.isEmpty()) { throw new IllegalArgumentException("context.newPage takes no arguments; call goto(url) on the returned page"); }
      // The context is shared. Opening through the task makes the page its own before the script sees it.
      dispatch.run();
      return pack(opener.get());
    }
    if (name.equals("setViewportSize") && args.size()==1) {
      JSONObject size=args.getJSONObject(0); args=JSONArray.of(size.get("width"),size.get("height"));
    }
    if (name.equals("waitForTimeout")) {
      long limit=remainingMs.getAsLong();
      if (args.size()!=1 || !(args.get(0) instanceof Number n) || !(n.doubleValue()>=0 && n.doubleValue()<=limit)) {
        throw new IllegalArgumentException("waitForTimeout requires 0.."+limit+" ms (remaining script timeout; --timeout is in seconds)");
      }
    }
    if (name.equals("pdf") || name.equals("screenshot")) {
      JSONObject receipt=capture(receiver,api,name,args,dispatch);
      return name.equals("pdf") ? receipt.getString("path") : receipt;
    }
    if (name.equals("json")) { return pack(JSON.parse((String)PlaywrightArguments.invoke(this,receiver,api,"text",new JSONArray()))); }
    args=actionOptions(receiver,name,args);
    boolean read=Set.of("page","locator","frame","frameLocator","elementHandle").contains(group) && READS.contains(name);
    Object result;
    if (receiver instanceof Locator loc && DocumentRead.supports(name,args)) {
      result=DocumentRead.run(this,loc,locatorFrames.get(loc),name,args,readTimeouts,remainingMs.getAsLong());
    } else {
      result=PlaywrightArguments.invoke(this,receiver,api,PlaywrightSurface.ALIASES.getOrDefault(name,name),args,
          read ? () -> {} : dispatch);
    }
    if (result instanceof Locator || result instanceof List<?> && name.equals("all")) {
      Object frame=receiver instanceof Frame || receiver instanceof FrameLocator ? receiver : locatorFrames.get(receiver);
      if (frame!=null) {
        if (result instanceof List<?> list) { list.forEach(item -> locatorFrames.put(item,frame)); }
        else { locatorFrames.put(result,frame); }
      }
    }
    if (receiver instanceof Page p && name.equals("setDefaultTimeout")) {
      explicitDefaults.add(p); readTimeouts.put(p,args.getDoubleValue(0));
    }
    return pack(result);
  }

  /** True for a call that has no time limit of its own: it neither waits by design nor was given a timeout. */
  public boolean unbounded(String method,JSONObject params) {
    String name=method.substring(method.indexOf('.')+1);
    return !name.startsWith("waitFor") && explicitDefaults.isEmpty() && params.getJSONArray("args").stream()
        .noneMatch(arg -> arg instanceof JSONObject options && options.containsKey("timeout"));
  }

  private JSONArray actionOptions(Object receiver,String name,JSONArray args) {
    boolean selector=receiver instanceof Page || receiver instanceof Frame;
    if (!selector && !(receiver instanceof Locator || receiver instanceof ElementHandle)) { return args; }
    int required=switch(name) {
      case "click","dblclick","check","uncheck","hover","tap","clear","scrollIntoViewIfNeeded","selectText" -> 0;
      case "blur","focus" -> receiver instanceof ElementHandle ? -1 : 0;
      case "fill","press","type","pressSequentially","setChecked","selectOption","setInputFiles","dragTo","dragAndDrop" -> 1;
      default -> -1;
    };
    if (required < 0) { return args; }
    if (selector) { required++; }
    if (args.size()!=required && (args.size()!=required+1 || !(args.get(required) instanceof JSONObject))) { return args; }
    JSONObject options=args.size()==required ? new JSONObject() : new JSONObject(args.getJSONObject(required));
    if (options.containsKey("timeout")) { return args; }
    Page page=receiver instanceof Page p ? p : receiver instanceof Frame f ? f.page()
        : receiver instanceof Locator loc ? loc.page() : current.get();
    if (explicitDefaults.contains(page)) { return args; }
    double timeout=Math.max(1,Math.min(ACTION_MS,remainingMs.getAsLong()));
    if (Set.of("click","dblclick","hover","tap","check","uncheck","setChecked").contains(name) && !options.containsKey("position")
        && !options.getBooleanValue("force") && !options.getBooleanValue("trial")) {
      Locator loc=receiver instanceof Locator l ? l : selector && args.get(0) instanceof String s
          ? receiver instanceof Frame f ? f.locator(s) : page.locator(s) : null;
      Boolean checked=switch (name) {
        case "check" -> Boolean.TRUE;
        case "uncheck" -> Boolean.FALSE;
        case "setChecked" -> args.getBoolean(required-1);
        default -> null;
      };
      if (loc!=null) { timeout=ActionProbe.pointerTimeout(loc,timeout,checked); }
    }
    JSONArray copy=new JSONArray(args.subList(0,required));
    options.put("timeout",timeout); copy.add(options);
    return copy;
  }
  public String failureScreenshot(Object target) {
    if (!(target instanceof Locator loc)) { return null; }
    try {
      if (loc.count()==1 && loc.isVisible()) {
        return capture(loc,Locator.class,"screenshot",JSONArray.of(JSONObject.of("timeout",500)),() -> {}).getString("path");
      }
    } catch (RuntimeException unavailable) { /* Never retry a failed action for evidence. */ }
    return null;
  }
  private JSONObject capture(Object receiver,Class<?> api,String method,JSONArray args,Runnable dispatch) {
    JSONObject receipt=ScriptArtifact.capture(this,task,receiver,api,method,args,dispatch);
    artifacts.add(receipt);
    return receipt;
  }
}
