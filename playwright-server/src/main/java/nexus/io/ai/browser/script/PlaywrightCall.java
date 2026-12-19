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
  private final List<Object> handles = new ArrayList<>();
  private final IdentityHashMap<Object,Integer> ids = new IdentityHashMap<>();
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
  public Object execute(String method, JSONObject params) {
    String[] parts = method.split("\\.",2);
    String group=parts[0], name=parts[1];
    Object receiver=receiver(group,params.getIntValue("id"));
    Class<?> api=api(receiver);
    JSONArray args=params.getJSONArray("args");
    if (group.equals("expect") && PlaywrightSurface.EXPECT.contains(name)) {
      boolean loc=receiver instanceof Locator;
      String javaName=switch(name) { case "toBeVisible" -> "isVisible"; case "toBeHidden" -> "isHidden";
        case "toContainText" -> "containsText"; default -> "has"+name.substring(6); };
      return pack(PlaywrightArguments.invoke(this,loc?assertThat((Locator)receiver):assertThat((Page)receiver),
          loc?LocatorAssertions.class:PageAssertions.class,javaName,args));
    }
    if (api == null || !PlaywrightSurface.group(api).equals(group)) { throw new IllegalArgumentException("Incorrect script receiver: "+group); }
    if (!PlaywrightSurface.scopeAllows(api,name)) { throw new IllegalArgumentException(method+" affects the shared browser outside this task; use task lifecycle commands"); }
    if (!PlaywrightSurface.NAMES.get(group).contains(name)) { throw new IllegalArgumentException("Unknown Playwright member: "+method); }
    if (receiver instanceof BrowserContext ctx && name.equals("pages")) { return pack(ctx.pages().stream().filter(owns).toList()); }
    if (receiver instanceof BrowserContext && name.equals("newPage")) {
      if (!args.isEmpty()) { throw new IllegalArgumentException("context.newPage takes no arguments; call goto(url) on the returned page"); }
      // The context is shared. Opening through the task makes the page its own before the script sees it.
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
      JSONObject receipt=capture(receiver,api,name,args);
      return name.equals("pdf") ? receipt.getString("path") : receipt;
    }
    if (name.equals("json")) { return pack(JSON.parse((String)PlaywrightArguments.invoke(this,receiver,api,"text",new JSONArray()))); }
    args=actionOptions(receiver,name,args);
    Object result=PlaywrightArguments.invoke(this,receiver,api,PlaywrightSurface.ALIASES.getOrDefault(name,name),args);
    if (receiver instanceof Page p && name.equals("setDefaultTimeout")) { explicitDefaults.add(p); }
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
        return capture(loc,Locator.class,"screenshot",JSONArray.of(JSONObject.of("timeout",500))).getString("path");
      }
    } catch (RuntimeException unavailable) { /* Never retry a failed action for evidence. */ }
    return null;
  }
  private JSONObject capture(Object receiver,Class<?> api,String method,JSONArray args) {
    JSONObject receipt=ScriptArtifact.capture(this,task,receiver,api,method,args);
    artifacts.add(receipt);
    return receipt;
  }
}
