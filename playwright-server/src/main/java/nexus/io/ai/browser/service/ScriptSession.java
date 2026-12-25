package nexus.io.ai.browser.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import nexus.io.ai.browser.actions.registry.CommandTable;
import nexus.io.ai.browser.handler.ResponseFormatter;
import nexus.io.ai.browser.script.PlaywrightCall;
import nexus.io.ai.browser.script.ScriptSchema;
import nexus.io.ai.browser.script.ScriptExchange;
import nexus.io.ai.browser.script.ScriptNetwork;
import nexus.io.ai.browser.script.ScriptEvents;
import nexus.io.ai.browser.script.ScriptDiagnostic;
import nexus.io.ai.browser.util.CredentialRedactor;
import nexus.io.model.body.RespBodyVo;

final class ScriptSession {
  private final ActionService commands;
  private final PlaywrightService browser;
  private final Long id;
  private final JSONObject params;
  private final long deadlineNanos;
  private final List<Kv> steps = new CopyOnWriteArrayList<>();
  private final List<String> logs = new ArrayList<>();
  private volatile Kv active;
  private volatile boolean exhausted;
  private int spent;
  private final ScriptExchange exchange = new ScriptExchange();
  private ScriptNetwork network;
  private PlaywrightCall playwright;
  private ScriptEvents events;
  private BrowserInstance binding;
  private final Runnable cleanup = this::closeListeners;
  private boolean privateState;
  private Page failedPage;
  private int failedStep;

  synchronized void reserve() {
    if (++spent > 200) { exhausted = true; throw new IllegalStateException("Maximum of 200 steps exceeded"); }
  }

  ScriptSession(ActionService commands, PlaywrightService browser, Long id, JSONObject params, long timeoutMs) {
    this.commands = commands; this.browser = browser; this.id = id; this.params = params;
    deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
  }

  /** A script often prints only error.message, so the code has to be part of it. */
  static String coded(Object code, String message) {
    if (code == null || (message != null && message.contains(code.toString()))) { return message; }
    return "[" + code + "] " + message;
  }

  private void closeListeners() {
    try {
      if (events != null) { events.close(); }
    } finally {
      if (network != null) { network.close(); }
    }
  }

  RespBodyVo execute() {
    JSONObject result;
    try { result = exchange.run(ScriptSchema.input(params).fluentPut("timeoutMs",remainingMs()), this::step); }
    catch (RuntimeException | StackOverflowError fault) {
      result = exchange.stopped(fault);
    }
    finally {
      if (binding != null && binding.externalBrowser != null) {
        // Detach consumes this list before closing CDP. Never unroute a disconnected page twice.
        List<Runnable> listeners = binding.listenerCleanup.get(binding.page);
        if (listeners != null && listeners.remove(cleanup)) { cleanup.run(); }
      } else {
        cleanup.run();
      }
    }
    boolean ok = result.getBooleanValue("ok") && !exhausted;
    String message = exhausted ? "Maximum of 200 steps exceeded" : safe(ScriptDiagnostic.message(result.getString("message")));
    RespBodyVo response = ok ? RespBodyVo.ok() : RespBodyVo.fail(message);
    Kv data = Kv.by("result", result.get("result")).set("logs", logs);
    if (playwright != null) { data.set("artifacts",playwright.artifacts()); }
    if (ok && !privateState && playwright != null && !playwright.images().isEmpty()) {
      data.set("images",playwright.images());
    }
    data.set("vm",result.get("vm"));
    if (!ok) {
      int index = result.getIntValue("step");
      if (result.get("cause") instanceof JSONObject cause && cause.containsKey("phase")) {
        // A bridge failure may have occurred while encoding private data. Do not echo it through the journal.
        steps.forEach(step -> step.set("params", "[redacted]"));
        privateState = true;
      }
      data.set("errorCode", exhausted ? "STEP_LIMIT" : result.getString("code")).set("failedStep",
          index > 0 && index <= steps.size() ? failed(steps.get(index-1),index)
          : Kv.by("step", steps.size()+1).set("method", "script"));
      if (result.getJSONObject("cause")!=null) { data.set("cause",result.getJSONObject("cause")); }
      if (result.getString("frame")!=null) { data.set("frame",safe(result.getString("frame"))); }
    }
    // A refused attach must not read the old device, which may be unavailable or unrelated.
    boolean discoveryFailure=!ok && !steps.isEmpty() && List.of("attach","targets").contains(steps.getLast().getStr("method"));
    if (!discoveryFailure && (!ok || params.getBooleanValue("state")) && !privateState && !params.getBooleanValue("sensitive")
        && browser.getInstance(id) != null && (binding==null || binding==browser.getInstance(id))) {
      CommandControl.checkpoint("script-state");
      // A step on another tab is explained by that tab, not by the current one.
      boolean elsewhere = !ok && failedPage != null && result.getIntValue("step") == failedStep;
      RespBodyVo state = elsewhere ? browser.observeTab(binding,failedPage) : null;
      if (state == null || !state.isOk()) {
        state = commands.executeScriptStep(this,id,"get_browser_state",JSONObject.of("includeElements",false,"highlight",false,"screenshot",false));
      }
      if (state.isOk() && state.getData() instanceof Kv s) {
        Kv shown = Kv.by("tabs",s.get("tabs")).set("text",s.get("text")).set("url",s.get("url")).set("title",s.get("title"));
        if (s.get("tab") != null) { shown.set("tab",s.get("tab")); }
        data.set("state", ScriptDiagnostic.state(shown));
      }
    }
    response.setData(data);
    return response;
  }

  private static Kv failed(Kv step, int index) {
    Kv failed = Kv.by("step",index).set("method",step.get("method"));
    return step.get("reason") == null ? failed : failed.set("reason",step.get("reason"));
  }

  RespBodyVo journal(RespBodyVo result) {
    Kv data = result.getData() instanceof Kv kv ? kv : new Kv();
    data.set("steps", List.copyOf(steps)).set("stepCount", steps.size());
    if (!result.isOk() && active != null) { data.set("failedStep", active); }
    result.setData(data);
    return result;
  }

  /** The page of a failed step when it is another open tab than the current one. */
  private Page otherTab(Object target) {
    if (binding == null || target == null || binding.pages.size() < 2) { return null; }
    try {
      Page page = target instanceof Page p ? p : target instanceof Locator l ? l.page()
          : target instanceof Frame f ? f.page()
          : target instanceof ElementHandle e && e.ownerFrame() != null ? e.ownerFrame().page() : null;
      return page == null || page == binding.page || !binding.pages.contains(page) ? null : page;
    } catch (RuntimeException unavailable) { return null; }
  }

  private JSONObject step(JSONObject call) {
    CommandControl.checkpoint("script-step");
    reserve();
    String method = call.getString("method"), kind = call.getString("kind");
    JSONObject args = call.getJSONObject("params");
    int number = steps.size()+1;
    long start = System.nanoTime();
    Kv entry = Kv.by("method", method).set("step", number).set("params", "[redacted]");
    Kv parent=active;
    active = entry; steps.add(entry);
    JSONObject reply = new JSONObject();
    Object target=null;
    boolean hidden=params.getBooleanValue("sensitive") || (args!=null && args.getBooleanValue("sensitive"));
    boolean privateValue=false;
    try {
      if (args == null || method == null || method.length() > 128) { throw new IllegalArgumentException("Invalid script call"); }
      if (!"playwright".equals(kind)) { entry.set("params",ScriptDiagnostic.summary(method,args,hidden,false)); }
      privateState |= hidden;
      if ("log".equals(kind)) { logs.add(safe(args.getString("values"))); }
      else if ("playwright".equals(kind)) {
        if (privateState && method.endsWith(".screenshot")) {
          throw new IllegalArgumentException("Screenshots are disabled for sensitive scripts");
        }
        BrowserInstance instance = browser.getInstance(id);
        if (instance == null) { throw new IllegalStateException("No page for this task; start or attach first"); }
        if (method.equals("page.close") && instance.externalBrowser!=null) { throw new IllegalArgumentException("Cannot close an externally owned page; detach the task instead"); }
        if (method.equals("context.newPage") && instance.externalBrowser!=null) { throw new IllegalArgumentException("Cannot open a page in an externally owned browser"); }
        bind(instance);
        target=playwright.receiver(method.split("\\.",2)[0],args.getIntValue("id"));
        privateValue=ScriptDiagnostic.privateInput(method,target,args.getJSONArray("args"));
        privateState |= privateValue;
        entry.set("params",ScriptDiagnostic.summary(method,args,hidden,privateValue));
        CommandControl.Action action = new CommandControl.Action();
        if (method.equals("page.waitForEvent")) {
          reply.put("value",events.popup((com.microsoft.playwright.Page)target,args.getJSONArray("args").getJSONObject(0),remainingMs()));
        } else if (List.of("page.on","page.once","page.off","page.route","page.unroute").contains(method)) {
          com.alibaba.fastjson2.JSONArray values=args.getJSONArray("args");
          action.dispatch();
          events.change((com.microsoft.playwright.Page)target,method.substring(5),values.get(0),values.getString(1));
        } else {
          PlaywrightCall calls=playwright;
          reply.put("value", StepLimit.run(calls.unbounded(method,args) ? PlaywrightService.commandTimeoutMs() : 0, method, () -> calls.execute(method,args,action::dispatch)));
        }
        action.completed();
      } else if ("network".equals(kind)) {
        BrowserInstance instance = browser.getInstance(id);
        if (instance == null) { throw new IllegalStateException("No page for this task"); }
        bind(instance);
        if (network == null) {
          network = new ScriptNetwork(playwright, () -> browser.ensureRequestRecorder(instance),
              r -> PlaywrightService.recordResponse(instance,r).request.getStr("requestId"), this::responseBody);
        }
        reply.put("value",network.apply(method,args));
      } else { registry(method,args,reply); }
      reply.putIfAbsent("ok", true);
    } catch (RuntimeException error) {
      String reason = ScriptDiagnostic.reason(error);
      String message = hidden || privateValue ? "[redacted]" : target == null ? ScriptDiagnostic.message(error.getMessage())
          : privateState && "several_matches".equals(reason) ? ActionError.actionReason(error.getMessage(),null)
          : ScriptDiagnostic.failure(method,target,args.getJSONArray("args"),error);
      if (reason != null) { entry.set("reason",reason); }
      failedPage = otherTab(target); failedStep = number;
      reply = JSONObject.of("ok",false,"code","SCRIPT_CALL_FAILED","message",safe(message));
      if (playwright != null && params.getBooleanValue("failureScreenshot") && !privateState) {
        CommandControl.checkpoint("script-failure-screenshot");
        String screenshot = playwright.failureScreenshot(target);
        if (screenshot != null) { entry.set("screenshot",screenshot); }
      }
    }
    reply.put("step",number);
    Kv done = new Kv(); done.putAll(entry);
    done.set("ok",reply.get("ok")).set("ms",(System.nanoTime()-start)/1_000_000);
    if (!reply.getBooleanValue("ok")) { done.set("code",reply.get("code")); }
    steps.set(number-1,done); active = parent;
    return reply;
  }

  private long remainingMs() { return Math.max(0,(deadlineNanos-System.nanoTime())/1_000_000); }

  private void bind(BrowserInstance instance) {
    if (binding==instance) { return; }
    if (binding!=null) { throw new IllegalStateException("Task was replaced; start a new script for the new browser"); }
    binding=instance;
    playwright=new PlaywrightCall(() -> instance.page,instance.pages::contains,()->browser.openPage(instance),id,this::remainingMs);
    playwright.screenshotOptions(params.getBooleanValue("temporaryScreenshots"),params.getBooleanValue("attachImages"));
    CommandControl owner=CommandControl.current();
    events=new ScriptEvents(exchange,playwright,instance.scriptDialogPages,()->CommandControl.current()==owner);
    if (instance.externalBrowser != null) {
      instance.listenerCleanup.computeIfAbsent(instance.page, ignored -> new ArrayList<>()).add(cleanup);
    }
  }

  private String responseBody(String requestId) {
    if (requestId == null || requestId.isBlank()) { throw new IllegalArgumentException("Missing response handle"); }
    RespBodyVo result = browser.getResponseBody(id, null, null, 262144, requestId);
    if (!result.isOk() || !(result.getData() instanceof Kv data) || !Boolean.TRUE.equals(data.get("bodyAvailable"))) {
      throw new IllegalStateException("Recorded response body unavailable: " + requestId);
    }
    if (Boolean.TRUE.equals(data.get("truncated"))) { throw new IllegalArgumentException("Recorded body truncated"); }
    return data.getStr("body");
  }

  private String safe(String text) {
    if (text == null) { return ""; }
    if (params.getBooleanValue("sensitive")) { return "[redacted]"; }
    return CredentialRedactor.redactBody(text.substring(0, Math.min(600,text.length())));
  }

  private void registry(String method, JSONObject args, JSONObject reply) {
    if (CommandTable.get(method) == null) {
      reply.putAll(JSONObject.of("ok", false, "code", "UNKNOWN_METHOD", "message", "Unknown method: " + method + "; did you mean " + CommandTable.suggest(method,3) + "?"));
      return;
    }
    if ("run_script".equals(method)) { throw new IllegalArgumentException("Nested scripts cannot run"); }
    Kv schema = ScriptSchema.SCHEMA.stream().filter(row -> method.equals(row.getStr("method"))).findFirst().orElseThrow();
    List<String> keys = java.util.Arrays.stream((schema.getStr("parameters")+" "+schema.getStr("common")).trim().split(" +"))
        .map(field -> field.split(":")[0]).toList();
    for (String key : args.keySet()) {
      if (!keys.contains(key)) {
        String bounded = key.substring(0, Math.min(80,key.length()));
        String near = keys.stream().min(java.util.Comparator.comparingInt(k -> CommandTable.distance(bounded,k))).orElse("(none)");
        throw new IllegalArgumentException("Unknown parameter: " + bounded + "; did you mean " + near + "?");
      }
    }
    long start = System.currentTimeMillis();
    if (privateState) { args.put("sensitive",true); }
    RespBodyVo result = commands.executeScriptStep(this,id,method,args);
    String envelope = JSONObject.of("id",id,"method",method,"responseMode","compact","params",JSONObject.of("sensitive",true)).toJSONString();
    ResponseFormatter.format(result,envelope);
    RespBodyVo evidence = result.isOk() ? RespBodyVo.ok() : RespBodyVo.fail("Step failed");
    nexus.io.ai.browser.handler.CommandTraceLog.record(envelope,evidence,start);
    if (result.isOk()) { reply.put("value",JSONObject.of("ok",true,"code",result.getCode(),"data",result.getData())); }
    else {
      Object errorCode = result.getData() instanceof Map<?,?> d ? d.get("errorCode") : null;
      boolean sensitive = args.getBooleanValue("sensitive") || method.startsWith("input_") || method.contains("cookie") || method.contains("credentials");
      reply.putAll(JSONObject.of("ok",false,"message",sensitive ? "[redacted]" : coded(errorCode,safe(result.getMsg())),
          "code",errorCode != null ? errorCode : "METHOD_FAILED"));
      // A refused command says what to do instead. The script error carries only the message.
      if (!sensitive && result.getData() instanceof Map<?,?> d && "not-started".equals(d.get("actionStatus")) && d.get("hint") instanceof String hint) {
        reply.put("message",reply.getString("message")+". "+hint);
      }
    }
  }
}
