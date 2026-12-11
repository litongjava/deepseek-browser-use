package nexus.io.ai.browser.script;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;
import nexus.io.ai.browser.actions.registry.CommandSchema;
import nexus.io.ai.browser.actions.registry.CommandTable;

public final class ScriptSchema {
  public static final List<Kv> SCHEMA = CommandSchema.describe(CommandTable.names());
  private static final JSONObject TYPES = new JSONObject();
  public static final String DECLARATIONS;
  static {
    StringBuilder spec = new StringBuilder("type Params = Record<string, unknown>;\n"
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
      TYPES.put(name, both);
      spec.append(both).append('\n');
    }
    spec.append("}\ndeclare const browserUse: BrowserUse;\ninterface ScriptOptions { commandTimeoutMs?: number; sensitive?: boolean; expect?: Params; precondition?: Params; readback?: string; snapshotVersion?: number | string }\n");
    for (String group : List.of("page", "locator", "expect", "keyboard", "mouse")) {
      spec.append("interface Script").append(cap(group)).append(" {\n");
      for (String name : PlaywrightCall.METHODS.get(group)) { spec.append("  ").append(name).append("(...args: any[]): any;\n"); }
      if (Set.of("page", "locator").contains(group)) {
        for (String name : PlaywrightCall.FACTORIES) {
          if (group.equals("locator") || !Set.of("nth", "filter", "first", "last").contains(name)) {
            spec.append("  ").append(name).append("(...args: any[]): ScriptLocator;\n");
          }
        }
      }
      spec.append(switch (group) {
        case "page" -> """
              keyboard: ScriptKeyboard; mouse: ScriptMouse; context(): ScriptContext;
              waitForRequest(test: string | RegExp | ((r: ScriptRequest) => boolean | Promise<boolean>), options?: {timeout?: number}): PromiseLike<ScriptRequest>;
              waitForResponse(test: string | RegExp | ((r: ScriptResponse) => boolean | Promise<boolean>), options?: {timeout?: number}): PromiseLike<ScriptResponse>;
              route(pattern: string, handler: RouteHandler): void; unroute(pattern: string, handler?: RouteHandler): void;
            """;
        case "locator" -> "  all(): ScriptLocator[];\n"; default -> "";
      }).append("}\n");
    }
    DECLARATIONS = spec + """
        interface ScriptRequest { url(): string; headers(): Record<string,string>; method(): string; resourceType(): string }
        interface ScriptResponse { url(): string; headers(): Record<string,string>; status(): number; ok(): boolean; request(): ScriptRequest; text(): string; json(): any }
        interface ScriptRoute { request(): ScriptRequest; fulfill(options: {status?: number; contentType?: string; headers?: Record<string,string>; body?: string; json?: unknown}): void; abort(): void; continue(): void }
        type RouteHandler = (route: ScriptRoute, request: ScriptRequest) => void | Promise<void>;
        """ + "interface ScriptContext { grantPermissions(permissions: string[], options?: {origin?: string}): void }\n"
        + "declare const page: ScriptPage, context: ScriptContext;\ndeclare function expect(target: ScriptPage | ScriptLocator): ScriptExpect;\n";
  }
  private static String cap(String s) { return Character.toUpperCase(s.charAt(0)) + s.substring(1); }
  public static JSONObject input(JSONObject params) {
    return JSONObject.of("code", params.getString("code"), "args", params.getJSONObject("args"), "schema", SCHEMA,
        "types", TYPES, "declarations", DECLARATIONS);
  }
  private ScriptSchema() {}
}
