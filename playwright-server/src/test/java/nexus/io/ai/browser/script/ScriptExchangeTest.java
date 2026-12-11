package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ScriptExchangeTest {
  @Test(timeout=10000) public void routeCallbackRetainsClosureAndReturnsDecisionToBlockedAction() {
    ScriptExchange exchange=new ScriptExchange();
    JSONObject input=JSONObject.of("schema",new JSONArray(),"types",new JSONObject(),"code","""
        const status = 202;
        await page.route('**/fixture', async route => {
          await Promise.resolve();
          await route.fulfill({status, json:{seen:route.request().method()}});
        });
        return await page.goto('https://fixture.invalid/fixture');
        """);
    JSONObject result=exchange.run(input, request->{
      if ("route".equals(request.getString("method"))) {return JSONObject.of("ok",true);}
      assertEquals("page.goto",request.getString("method"));
      JSONObject decision=exchange.callback(JSONObject.of("id",1,"request",JSONObject.of("method","GET")));
      assertEquals("fulfill",decision.getString("action"));
      assertEquals(202,decision.getIntValue("status"));
      return JSONObject.of("ok",true,"value",decision.getString("body"));
    });
    assertTrue(result.toString(),result.getBooleanValue("ok"));
    assertEquals("{\"seen\":\"GET\"}",result.getString("result"));
  }
}
