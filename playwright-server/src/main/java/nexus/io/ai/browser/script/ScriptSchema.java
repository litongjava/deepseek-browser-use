package nexus.io.ai.browser.script;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;
import nexus.io.ai.browser.actions.registry.CommandSchema;
import nexus.io.ai.browser.actions.registry.CommandTable;

public final class ScriptSchema {
  public static final List<Kv> SCHEMA = CommandSchema.describe(CommandTable.names());
  private static final JSONObject TYPES = new JSONObject();
  public static final String DECLARATIONS;
  public static final String MEMBERS;
  private static final String RETURN_SHAPE="// const r = await browserUse.getTitle(); return r -> .data.title; return {r} -> .r.data.title. With --state prefix .result.\n";
  private static final String PAGE_WAIT_SIGNATURE = "waitForFunction(expression: string | ((...args: any[]) => unknown), "
      + "arg?: unknown, options?: { timeout?: number; pollingInterval?: number }): ScriptJsHandle | PromiseLike<ScriptJsHandle>;";
  private static final String PAGE_WAIT_HELP = """
      Pass a function or expression string, then its optional argument, then options.
      Use `null` as the second argument when only passing options. `timeout` is in milliseconds.
      Without event callbacks the call returns a JSHandle or throws synchronously.
      Use `await` inside `try/catch`; do not chain `.catch()` directly.

      ```js
      let handle;
      try {
        handle = await page.waitForFunction(() => document.readyState === 'complete', null, { timeout: 5000 });
        return await handle.jsonValue();
      } catch (error) {
        return { ok: false, code: error.code };
      } finally {
        if (handle) { await handle.dispose(); }
      }
      ```""";
  static {
    StringBuilder spec = new StringBuilder(RETURN_SHAPE
        + "// Playwright actions default to 6500 ms (stable covers fail sooner); explicit timeouts, navigation and waits are unchanged.\n"
        + "// Before clicking: const pending = page.waitForEvent('popup'); after clicking: const popup = await pending. Registry expectPopup can return sameTabNavigated + urlAfter.\n"
        + "// Use page.evaluate for window/document/location. Timers run only within the remaining script time.\n"
        + "declare function setTimeout(fn: (...args: any[]) => void, delay?: number, ...args: any[]): number;\n"
        + "declare function clearTimeout(id: number): void;\n"
        + "type Params = Record<string, unknown>;\n"
        + "interface Envelope { ok: boolean; code: number; data: any; msg?: string }\n"
        + "interface BrowserUse {\n  args: Params; log(...values: unknown[]): void; methods(): Params[];\n"
        + "  help(method?: string): string; requests(filter?: string | Params): Params[];\n"
        + "  run(method: string, params?: Params): Envelope;\n");
    for (Kv row : SCHEMA) {
      String name = row.getStr("method"), fields = row.getStr("parameters");
      String params = fields.isBlank() ? "{}" : "{ " + Arrays.stream(fields.split(" +")).map(f -> {
        String[] pair = f.split(":");
        String type = switch (pair[1].replace("!", "")) {
          case "integer", "number" -> "number"; case "object" -> "Params"; case "array" -> "unknown[]";
          default -> pair[1].replace("!", "");
        };
        return pair[0] + (pair[1].endsWith("!") ? ": " : "?: ") + type;
      }).collect(Collectors.joining("; ")) + " }";
      String sig = "(params" + (fields.contains("!") ? ": " : "?: ") + params + " & ScriptOptions): Envelope;";
      String camel = java.util.regex.Pattern.compile("_([a-z])").matcher(name).replaceAll(m -> m.group(1).toUpperCase(java.util.Locale.ROOT));
      String both = "  " + name + sig + (camel.equals(name) ? "" : "\n  " + camel + sig);
      TYPES.put(name, RETURN_SHAPE + both);
      spec.append(both).append('\n');
    }
    spec.append("}\ndeclare const browserUse: BrowserUse;\ninterface ScriptOptions { commandTimeoutMs?: number; sensitive?: boolean; expect?: Params; precondition?: Params; readback?: string; snapshotVersion?: number | string }\n");
    for (String group : PlaywrightSurface.NAMES.keySet()) {
      spec.append("interface Script").append(cap(group)).append(" {\n");
      for (String name : PlaywrightSurface.NAMES.get(group)) {
        if (group.equals("page") && name.equals("waitForEvent")) {
          spec.append("  waitForEvent(event: 'popup', options?: {timeout?: number}): PromiseLike<ScriptPage>;\n");
          continue;
        }
        if (group.equals("page") && name.equals("waitForFunction")) {
          spec.append("  /**\n   * ").append(PAGE_WAIT_HELP.replace("\n", "\n   * ")).append("\n   */\n  ")
              .append(PAGE_WAIT_SIGNATURE).append('\n');
          continue;
        }
        boolean property=(group.equals("page") || group.equals("context")) && List.of("request","keyboard","mouse","clock","touchscreen").contains(name);
        spec.append("  ").append(name).append(property ? ": Script"+cap(name.equals("request")?"apiRequest":name)+";\n" : "(...args: any[]): any;\n");
      }
      spec.append("}\n");
    }
    DECLARATIONS = spec + "declare const page: ScriptPage, context: ScriptContext;\ndeclare function expect(target: ScriptPage | ScriptLocator): ScriptExpect;\n";
    StringBuilder table=new StringBuilder("# Script Playwright members\n\nGenerated from the bridge's public interfaces and JS adapters.\n\n");
    PlaywrightSurface.NAMES.forEach((group,names) -> table.append("- **").append(group).append("**: `").append(String.join("`, `",names)).append("`\n"));
    MEMBERS=table.append("\n### page.waitForFunction\n\n`").append(PAGE_WAIT_SIGNATURE).append("`\n\n")
        .append(PAGE_WAIT_HELP).append('\n').toString();
  }
  private static String cap(String s) { return Character.toUpperCase(s.charAt(0)) + s.substring(1); }
  public static JSONObject input(JSONObject params) {
    return JSONObject.of("code", params.getString("code"), "args", params.getJSONObject("args"));
  }
  static JSONObject catalog() { return JSONObject.of("schema",SCHEMA,"types",TYPES,"declarations",DECLARATIONS,"members",MEMBERS); }
  private ScriptSchema() {}
}
