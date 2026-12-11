package nexus.io.ai.browser.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;
import nexus.io.ai.browser.actions.registry.CommandTable;
import nexus.io.ai.browser.handler.ResponseFormatter;
import nexus.io.ai.browser.script.PlaywrightCall;
import nexus.io.ai.browser.script.ScriptSchema;
import nexus.io.ai.browser.script.ScriptExchange;
import nexus.io.ai.browser.script.ScriptNetwork;
import nexus.io.ai.browser.util.CredentialRedactor;
import nexus.io.model.body.RespBodyVo;

final class ScriptSession {
  private final ActionService commands;
  private final PlaywrightService browser;
  private final Long id;
  private final JSONObject params;
  private final List<Kv> steps = new CopyOnWriteArrayList<>();
  private final List<String> logs = new ArrayList<>();
  private volatile Kv active;
  private volatile boolean exhausted;
  private int spent;
  private final ScriptExchange exchange = new ScriptExchange();
  private ScriptNetwork network;

  synchronized void reserve() {
    if (++spent > 200) { exhausted = true; throw new IllegalStateException("Maximum of 200 steps exceeded"); }
  }

  ScriptSession(ActionService commands, PlaywrightService browser, Long id, JSONObject params) {
    this.commands = commands; this.browser = browser; this.id = id; this.params = params;
  }

  RespBodyVo execute() {
    JSONObject result;
    try { result = exchange.run(ScriptSchema.input(params), this::step); }
    catch (RuntimeException | StackOverflowError fault) {
      result = JSONObject.of("ok", false, "code", "SCRIPT_ERROR", "message", "Script engine stopped: " + fault.getClass().getSimpleName());
    }
    finally { if (network != null) { network.close(); } }
    boolean ok = result.getBooleanValue("ok") && !exhausted;
    String message = exhausted ? "Maximum of 200 steps exceeded" : safe(result.getString("message"));
    RespBodyVo response = ok ? RespBodyVo.ok() : RespBodyVo.fail(message);
    Kv data = Kv.by("result", result.get("result")).set("logs", logs);
    if (!ok) {
      int index = result.getIntValue("step");
      data.set("errorCode", exhausted ? "STEP_LIMIT" : result.getString("code")).set("failedStep",
          index > 0 && index <= steps.size() ? steps.get(index - 1) : Kv.by("step", steps.size()+1).set("method", "script").set("message", message));
    }
    if ((!ok || params.getBooleanValue("state")) && browser.getInstance(id) != null) {
      CommandControl.checkpoint("script-state");
      RespBodyVo state = commands.executeScriptStep(this,id,"get_browser_state",JSONObject.of("includeElements",false,"highlight",false,"screenshot",false));
      if (state.isOk() && state.getData() instanceof Kv s) {
        data.set("state", Kv.by("tabs",s.get("tabs")).set("text",s.get("text")).set("url",s.get("url")).set("title",s.get("title")));
      }
    }
    response.setData(data);
    return response;
  }

  RespBodyVo journal(RespBodyVo result) {
    Kv data = result.getData() instanceof Kv kv ? kv : new Kv();
    data.set("steps", List.copyOf(steps)).set("stepCount", steps.size());
    if (!result.isOk() && active != null) { data.set("failedStep", active); }
    result.setData(data);
    return result;
  }

  private JSONObject step(JSONObject call) {
    CommandControl.checkpoint("script-step");
    reserve();
    String method = call.getString("method"), kind = call.getString("kind");
    JSONObject args = call.getJSONObject("params");
    int number = steps.size()+1;
    long start = System.nanoTime();
    Kv entry = Kv.by("method", method).set("step", number).set("params", "[redacted]");
    active = entry;
    JSONObject reply = new JSONObject();
    PlaywrightCall playwright = null;
    try {
      if (args == null || method == null || method.length() > 128) { throw new IllegalArgumentException("Invalid script call"); }
      if ("log".equals(kind)) { logs.add(safe(args.getString("values"))); }
      else if ("playwright".equals(kind)) {
        BrowserInstance instance = browser.getInstance(id);
        if (instance == null) { throw new IllegalStateException("No page for this task; start or attach first"); }
        CommandControl.dispatch();
        playwright = new PlaywrightCall(instance.page,id);
        reply.put("value", playwright.execute(method,args));
        CommandControl.actionCompleted();
      } else if ("network".equals(kind)) {
        if (network == null) {
          BrowserInstance instance = browser.getInstance(id);
          if (instance == null) { throw new IllegalStateException("No page for this task"); }
          network = new ScriptNetwork(() -> instance.page, exchange, () -> browser.ensureRequestRecorder(instance),
              r -> PlaywrightService.recordResponse(instance,r).request.getStr("requestId"), this::responseBody);
        }
        reply.put("value",network.apply(method,args));
      } else { registry(method,args,reply); }
      reply.putIfAbsent("ok", true);
    } catch (RuntimeException error) {
      reply = JSONObject.of("ok",false,"code","SCRIPT_CALL_FAILED","message",safe(error.getMessage()));
      if (playwright != null && params.getBooleanValue("failureScreenshot") && !params.getBooleanValue("sensitive")) {
        CommandControl.checkpoint("script-failure-screenshot");
        String screenshot = playwright.failureScreenshot(args.getJSONArray("chain"));
        if (screenshot != null) { entry = new Kv().set("method",method).set("step",number).set("params","[redacted]").set("screenshot",screenshot); }
      }
    }
    reply.put("step",number);
    Kv done = new Kv(); done.putAll(entry);
    done.set("ok",reply.get("ok")).set("ms",(System.nanoTime()-start)/1_000_000);
    if (!reply.getBooleanValue("ok")) { done.set("code",reply.get("code")).set("message",reply.get("message")); }
    steps.add(done); active = null;
    return reply;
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
    RespBodyVo result = commands.executeScriptStep(this,id,method,args);
    String envelope = JSONObject.of("id",id,"method",method,"responseMode","compact","params",JSONObject.of("sensitive",true)).toJSONString();
    ResponseFormatter.format(result,envelope);
    RespBodyVo evidence = result.isOk() ? RespBodyVo.ok() : RespBodyVo.fail("Step failed");
    nexus.io.ai.browser.handler.CommandTraceLog.record(envelope,evidence,start);
    if (result.isOk()) { reply.put("value",JSONObject.of("ok",true,"code",result.getCode(),"data",result.getData())); }
    else {
      boolean sensitive = args.getBooleanValue("sensitive") || method.startsWith("input_") || method.contains("cookie") || method.contains("credentials");
      reply.putAll(JSONObject.of("ok",false,"message",sensitive ? "[redacted]" : safe(result.getMsg()),
          "code",result.getData() instanceof Map<?,?> d && d.get("errorCode") != null ? d.get("errorCode") : "METHOD_FAILED"));
    }
  }
}
