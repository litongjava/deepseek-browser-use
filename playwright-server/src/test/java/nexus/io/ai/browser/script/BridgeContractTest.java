package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import org.junit.Test;
import com.alibaba.fastjson2.*;
import java.util.ArrayList;
import java.util.List;

public class BridgeContractTest {
  @Test public void declarationsOnlyAdvertiseGuestContracts() {
    for (String name:List.of("getClass","newCDPSession","newContext","createReadStream")) {
      assertFalse(PlaywrightSurface.NAMES.values().stream().anyMatch(names -> names.contains(name)));
    }
    assertTrue(ScriptSchema.DECLARATIONS.contains("boundingBox("));
    assertFalse(PlaywrightSurface.NAMES.get("context").contains("close"));
  }
  @Test public void pageWaitForFunctionHelpMatchesBothReferences() {
    String declarations = ScriptSchema.DECLARATIONS;
    int start = declarations.indexOf("interface ScriptPage {");
    String page = declarations.substring(start, declarations.indexOf("\n}", start));
    String signature = page.lines().map(String::strip).filter(line -> line.startsWith("waitForFunction(")).findFirst().orElseThrow();
    assertTrue(signature, signature.startsWith("waitForFunction(expression: string | "));
    assertTrue(signature.contains("arg?: unknown, options?: { timeout?: number; pollingInterval?: number }"));
    assertTrue(signature.endsWith(": ScriptJsHandle | PromiseLike<ScriptJsHandle>;"));
    assertTrue(ScriptSchema.MEMBERS.contains("`" + signature + "`"));
    for (String text : List.of("try/catch", ".catch()", "synchronously", "await page.waitForFunction(",
        "null, { timeout:", "await handle.jsonValue()", "finally", "await handle.dispose()")) {
      assertTrue(text, page.contains(text) && ScriptSchema.MEMBERS.contains(text));
    }
  }
  @Test public void pageWaitForFunctionExampleReadsAndReleasesHandle() {
    int start = ScriptSchema.MEMBERS.indexOf("```js\n", ScriptSchema.MEMBERS.indexOf("### page.waitForFunction"));
    assertTrue("missing page.waitForFunction example", start >= 0);
    String example = ScriptSchema.MEMBERS.substring(start+6, ScriptSchema.MEMBERS.indexOf("\n```", start+6));
    List<String> calls = new ArrayList<>();
    JSONObject result = ScriptVM.execute(ScriptSchema.input(JSONObject.of("code",example)), request -> {
      String method = request.getString("method");
      calls.add(method);
      Object value = switch (method) {
        case "page.waitForFunction" -> JSONObject.of("$pw",1,"kind","jsHandle");
        case "jsHandle.jsonValue" -> true;
        case "jsHandle.dispose" -> JSONObject.of("$void",true);
        default -> throw new AssertionError(method);
      };
      return JSONObject.of("ok",true,"value",value);
    });
    assertTrue(result.getBooleanValue("ok"));
    assertEquals(Boolean.TRUE,result.get("result"));
    assertEquals(List.of("page.waitForFunction","jsHandle.jsonValue","jsHandle.dispose"),calls);
  }
  @Test public void eachInvocationGetsFreshGlobalsAndClosures() {
    ScriptVM.execute(ScriptSchema.input(JSONObject.of("code","globalThis.leak=42; browserUse.args.x=1")),null);
    JSONObject res=ScriptVM.execute(ScriptSchema.input(JSONObject.of("code","typeof leak+':'+typeof browserUse.args.x")),null);
    assertEquals("undefined:undefined",res.getString("result"));
  }
  @Test public void optionsAndInputAreRedactedWithoutChangingActualCall() {
    JSONObject args=JSONObject.of("args",JSONArray.of("#login","secret-value",JSONObject.of("force",true,"token","hidden")));
    JSONObject summary=ScriptDiagnostic.summary("page.fill",args,false,true);
    assertEquals("#login",summary.getString("selector")); assertEquals("[redacted]",summary.getString("value"));
    assertTrue(summary.toJSONString().contains("force")); assertFalse(summary.toJSONString().contains("hidden"));
    assertEquals("secret-value",args.getJSONArray("args").getString(1));
    assertEquals("secret-value",ScriptDiagnostic.summary("page.fill",args,false,false).getString("value"));
    assertFalse(ScriptDiagnostic.summary("page.fill",args,true,false).toJSONString().contains("#login"));
  }
  @Test public void stateRedactsCredentialUrlsInTabsAndText() {
    String s="https://user:private@localhost/p?ok=1&%74oken=private";
    JSONObject state=ScriptDiagnostic.state(JSONObject.of("tabs",JSONArray.of(JSONObject.of("url",s)),"text",s));
    assertFalse(state.toJSONString(),state.toJSONString().contains("private"));
    assertTrue(state.getString("text").contains("ok=1"));
  }
}
