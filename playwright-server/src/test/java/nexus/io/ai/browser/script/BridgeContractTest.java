package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import org.junit.Test;
import com.alibaba.fastjson2.*;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.assertions.PageAssertions;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;

public class BridgeContractTest {
  @Test public void declarationsOnlyAdvertiseGuestContracts() {
    for (String name:List.of("getClass","newCDPSession","newContext","createReadStream")) {
      assertFalse(PlaywrightSurface.NAMES.values().stream().anyMatch(names -> names.contains(name)));
    }
    assertTrue(ScriptSchema.DECLARATIONS.contains("boundingBox("));
    assertFalse(PlaywrightSurface.NAMES.get("context").contains("close"));
  }
  @Test public void assertionNamesMatchJavaAndGeneratedHelp() {
    assertEquals(17,PlaywrightSurface.LOCATOR_EXPECT.size());
    assertEquals(2,PlaywrightSurface.PAGE_EXPECT.size());
    for (String name : PlaywrightSurface.NAMES.get("expect")) {
      boolean page=PlaywrightSurface.PAGE_EXPECT.containsKey(name);
      String method=(page ? PlaywrightSurface.PAGE_EXPECT : PlaywrightSurface.LOCATOR_EXPECT).get(name);
      Class<?> type=page ? PageAssertions.class : LocatorAssertions.class;
      assertTrue(name,Arrays.stream(type.getMethods()).anyMatch(m -> m.getName().equals(method)));
      assertTrue(name,ScriptSchema.MEMBERS.contains("`"+name+"`"));
      String declaration=ScriptSchema.DECLARATIONS.split("interface Script"+(page?"Page":"Locator")+"Expect ")[1].split("}")[0];
      assertTrue(name,declaration.contains("readonly not:") && declaration.contains(name+"("));
    }
  }
  @Test public void unknownAndWrongTargetAssertionsNeverReachPlaywright() {
    Locator locator=(Locator)Proxy.newProxyInstance(Locator.class.getClassLoader(),new Class<?>[]{Locator.class},
        (o,m,a) -> { throw new AssertionError(m); });
    Page page=(Page)Proxy.newProxyInstance(Page.class.getClassLoader(),new Class<?>[]{Page.class},(o,m,a) -> {
      if (m.getName().equals("locator")) { return locator; }
      throw new AssertionError(m);
    });
    PlaywrightCall bridge=new PlaywrightCall(()->page,p->true,()->page,1,()->30000);
    JSONObject result=ScriptVM.execute(ScriptSchema.input(JSONObject.of("code","""
        const l = page.locator('button');
        const errors = [];
        for (const check of [()=>expect(l).typo(), ()=>expect(l).not.toHaveTitle('x'), ()=>expect(page).toBeEnabled()]) {
          try { await check(); } catch (e) { errors.push(e.message); }
        }
        return errors;
        """)),req -> {
      try { return JSONObject.of("ok",true,"value",bridge.execute(req.getString("method"),req.getJSONObject("params"))); }
      catch (IllegalArgumentException e) { return JSONObject.of("ok",false,"message",e.getMessage()); }
    });
    assertTrue(result.toString(),result.getBooleanValue("ok"));
    JSONArray errors=result.getJSONArray("result");
    assertEquals("expect.typo is not supported; supported: "+String.join(", ",PlaywrightSurface.NAMES.get("expect")),errors.get(0));
    assertEquals("expect.not.toHaveTitle requires a Page, received Locator",errors.get(1));
    assertEquals("expect.toBeEnabled requires a Locator, received Page",errors.get(2));
  }
  @Test public void assertionFailureAndJournalDoNotEchoPrivateValues() {
    for (String name : List.of("expect.toHaveValue","expect.not.toHaveAttribute")) {
      JSONArray args=name.endsWith("Value") ? JSONArray.of("private") : JSONArray.of("value","private");
      RuntimeException failure=new IllegalArgumentException("private\nReceived: private",new AssertionError());
      assertFalse(ScriptDiagnostic.failure(name,null,args,failure).contains("private"));
      assertFalse(ScriptDiagnostic.summary(name,JSONObject.of("args",args),false,false).toString().contains("private"));
      assertTrue(args.contains("private"));
    }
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
