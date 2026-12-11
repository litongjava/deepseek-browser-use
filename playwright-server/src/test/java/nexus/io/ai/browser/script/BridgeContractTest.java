package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import org.junit.Test;
import com.alibaba.fastjson2.*;
import java.util.List;

public class BridgeContractTest {
  @Test public void declarationsOnlyAdvertiseGuestContracts() {
    for (String name:List.of("getClass","newCDPSession","newContext","createReadStream")) {
      assertFalse(PlaywrightSurface.NAMES.values().stream().anyMatch(names -> names.contains(name)));
    }
    assertTrue(ScriptSchema.DECLARATIONS.contains("boundingBox("));
    assertFalse(PlaywrightSurface.NAMES.get("context").contains("close"));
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
