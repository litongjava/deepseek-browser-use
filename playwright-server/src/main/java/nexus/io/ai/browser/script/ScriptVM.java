package nexus.io.ai.browser.script;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Function;

import com.alibaba.fastjson2.JSONObject;
import io.roastedroot.quickjs4j.core.Builtins;
import io.roastedroot.quickjs4j.core.Engine;
import run.endive.runtime.ByteArrayMemory;
import run.endive.wasm.types.MemoryLimits;

/** One WASM instance per invocation. No Java objects, host mounts or network handles cross the bridge. */
public final class ScriptVM {
  private static final int MAX_BYTES = 1 << 20;
  private static final int MAX_PAGES = 1024;
  private static volatile byte[] bootstrap;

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
      String source = resource("/META-INF/resources/webjars/acorn/8.15.0/dist/acorn.js") + "\n"
          + resource("/server-script/network.js") + "\n" + resource("/server-script/playwright.js") + "\n" + resource("/server-script/bindings.js")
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

  public static JSONObject execute(JSONObject input, Function<JSONObject, JSONObject> step) {
    String init = bounded(input.toJSONString());
    JSONObject[] completed = {null};
    Builtins bridge = Builtins.builder("scriptHost")
        .addVoidToString("input", () -> init)
        .addStringToString("step", json -> bounded(step.apply(JSONObject.parseObject(bounded(json))).toJSONString()))
        .addStringToVoid("complete", json -> {
          if (completed[0] != null) { throw new IllegalStateException("Script already completed"); }
          completed[0] = JSONObject.parseObject(bounded(json));
        }).build();
    try (Engine engine = Engine.builder().addBuiltins(bridge).withStdout(new Sink()).withStderr(new Sink())
        .withMemoryFactory(limits -> new ByteArrayMemory(new MemoryLimits(limits.initialPages(),
            Math.min(MAX_PAGES, limits.maximumPages())))).build()) {
      byte[] program = bootstrap;
      if (program == null) { program = bootstrap(engine); }
      engine.exec(engine.writeCompiled(program));
      if (completed[0] == null) { throw new IllegalStateException("Unsettled script Promise"); }
      return completed[0];
    }
  }
}
