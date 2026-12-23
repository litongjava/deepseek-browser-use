package nexus.io.ai.browser.script;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import nexus.io.ai.browser.actions.registry.CommandTable;
import io.roastedroot.quickjs4j.core.Builtins;
import io.roastedroot.quickjs4j.core.Engine;
import run.endive.runtime.ByteArrayMemory;
import run.endive.wasm.types.MemoryLimits;

/** One WASM instance per invocation. No Java objects, host mounts or network handles cross the bridge. */
public final class ScriptVM {
  private static final int MAX_BYTES = 1 << 20;
  private static final int MAX_PAGES = 1024;
  private static volatile byte[] bootstrap;
  private static CompletableFuture<Slot> spare;

  private ScriptVM() {}

  private static String resource(String path) {
    try (InputStream input = Objects.requireNonNull(ScriptVM.class.getResourceAsStream(path), path)) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read script runtime: " + path, e);
    }
  }

  private static synchronized byte[] bootstrap(Engine engine) {
    if (bootstrap == null) {
      String source = "const defaultCatalog="+ScriptSchema.catalog().toJSONString()+";\n"
          + resource("/META-INF/resources/webjars/acorn/8.15.0/dist/acorn.js") + "\n"
          + resource("/server-script/url.js") + "\n" + resource("/server-script/network.js") + "\n" + resource("/server-script/playwright.js") + "\n" + resource("/server-script/bindings.js")
          + "\n" + resource("/server-script/driver.js");
      int ptr = engine.compile(source);
      bootstrap = engine.readCompiled(ptr);
      engine.free(ptr);
    }
    return bootstrap;
  }

  private static final class Sink extends ByteArrayOutputStream {
    @Override public void write(int b) {}
    @Override public void write(byte[] b, int off, int len) {}
  }

  static String bounded(String text) {
    if (text == null || text.length() > MAX_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      throw new IllegalArgumentException("Script message exceeds 1 MiB");
    }
    return text;
  }

  /** Standby slots have never run guest code. Used engines are closed, not returned to the pool. */
  private static final class Slot {
    String init;
    JSONObject completed;
    JSONObject request;
    int replyStep;
    String phase="input";
    Function<JSONObject,JSONObject> step;
    final long start=System.nanoTime();
    final Engine engine;
    final int program;
    long deadline;
    final long engineMs, bindingsMs;

    // Runs only on the interruptible guest thread. There is no scheduler or callback to outlive the VM.
    private String timer(String delay) {
      long ms=Long.parseLong(delay);
      if (ms<0 || ms>(deadline-System.nanoTime())/1_000_000) { return "timeout"; }
      try { Thread.sleep(ms); }
      catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); return "cancelled"; }
      return System.nanoTime()<deadline ? "ready" : "timeout";
    }
    Slot() {
      Builtins bridge = Builtins.builder("scriptHost")
        .addVoidToString("input", () -> init)
        .addStringToString("timer", this::timer)
        .addStringToString("suggest", ScriptVM::suggest)
        .addStringToString("step", json -> {
          phase="request";
          request=JSONObject.parseObject(bounded(json));
          phase="dispatch";
          JSONObject reply=step.apply(request);
          phase="reply";
          replyStep=reply.getIntValue("step");
          String text=bounded(reply.toJSONString(JSONWriter.Feature.WriteMapNullValue));
          request=null;
          phase="engine";
          return text;
        })
        .addStringToVoid("complete", json -> {
          phase="result";
          if (completed != null) { throw new IllegalStateException("Script already completed"); }
          completed = JSONObject.parseObject(bounded(json));
        }).build();
      engine=Engine.builder().addBuiltins(bridge).withStdout(new Sink()).withStderr(new Sink())
        .withMemoryFactory(limits -> new ByteArrayMemory(new MemoryLimits(limits.initialPages(),
            Math.min(MAX_PAGES, limits.maximumPages())))).build();
      engineMs=ms(start);
      program=engine.writeCompiled(bootstrap(engine));
      bindingsMs=ms(start)-engineMs;
    }
  }
  private static long ms(long start) { return (System.nanoTime()-start)/1_000_000; }
  private static String suggest(String json) {
    JSONObject in=JSONObject.parseObject(bounded(json));
    String key=in.getString("key");
    return String.join(", ",in.getJSONArray("names").toList(String.class).stream()
        .filter(s -> s.length()<=128).limit(1024).map(s -> java.util.Map.entry(s,CommandTable.distance(key,s)))
        .sorted(Comparator.comparingInt(java.util.Map.Entry::getValue)).limit(3).map(java.util.Map.Entry::getKey).toList());
  }
  /** Exercise first-use parser, Promise jobs and JSON callbacks before accepting a real task. */
  public static void prime() {
    JSONObject input=JSONObject.of("code","await browserUse.log('ready'); return 1");
    JSONObject sample=execute(input,ignored -> JSONObject.of("ok",true));
    if (!sample.getBooleanValue("ok") || sample.getIntValue("result")!=1) { throw new IllegalStateException("Script runtime startup check failed"); }
    System.getLogger(ScriptVM.class.getName()).log(System.Logger.Level.INFO,"Script VM startup (ms): {0}",sample.getJSONObject("vm"));
  }
  private static synchronized void warm() {
    if (spare==null) { spare=CompletableFuture.supplyAsync(Slot::new); }
  }
  private static synchronized CompletableFuture<Slot> take() {
    warm(); CompletableFuture<Slot> result=spare; spare=null; warm(); return result;
  }
  public static JSONObject execute(JSONObject input, Function<JSONObject, JSONObject> step) {
    long start=System.nanoTime();
    Slot slot=take().join();
    long acquired=ms(start);
    try (Engine engine=slot.engine) {
      slot.deadline=start+Math.min(900000,input.getLongValue("timeoutMs",300000))*1_000_000L;
      slot.init=bounded(input.toJSONString()); slot.step=step;
      slot.phase="engine";
      engine.exec(slot.program);
      // exec drains Promise jobs. Only resume a timer if the top-level script is still pending afterwards.
      if (slot.completed==null) {
        int tick=engine.compileRaw("globalThis.__dsbTimerTick()".getBytes(StandardCharsets.UTF_8));
        while (slot.completed==null) {
          if (System.nanoTime()>=slot.deadline || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Script timer cancelled");
          }
          engine.exec(tick);
        }
      }
      slot.completed.put("vm",JSONObject.of("acquireMs",acquired,"engineBuildMs",slot.engineMs,"bindingsMs",slot.bindingsMs,"guestAndStepsMs",ms(start)-acquired));
      return slot.completed;
    } catch (IllegalArgumentException error) {
      JSONObject failure=ScriptDiagnostic.stopped(error,slot.phase,slot.request,ScriptDiagnostic.lines(input));
      if ("reply".equals(slot.phase) && slot.replyStep>0) { failure.put("step",slot.replyStep); }
      return failure;
    }
  }
}
