package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ScriptExchangeTest {
  @Test(timeout=10000) public void foreignPumpDefersToOwnerWithoutRepeatingStep() {
    ScriptExchange exchange=new ScriptExchange(); Thread owner=Thread.currentThread();
    java.util.List<String> calls=new java.util.ArrayList<>();
    JSONObject input=ScriptSchema.input(JSONObject.of("code","let count=0; page.on('console',()=>count++); await page.title(); return count"));
    JSONObject result=exchange.run(input,request -> {
      String method=request.getString("method"); calls.add(method);
      if (method.equals("page.on")) {
        Thread pump=new Thread(()->exchange.event(false,()->{
          assertSame(owner,Thread.currentThread());
          exchange.callback(JSONObject.of("id","event1","listener",true,"value","console"));
        },()->fail("event discarded")));
        pump.start();
        try { pump.join(); } catch (InterruptedException e) { throw new AssertionError(e); }
      }
      return JSONObject.of("ok",true);
    });
    assertEquals(result.toString(),1,result.getIntValue("result"));
    assertEquals(java.util.List.of("page.on","page.title"),calls);
  }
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
      String method=request.getString("method");
      if ("page.route".equals(method)) {return JSONObject.of("ok",true);}
      if ("route.request".equals(method)) {return JSONObject.of("ok",true,"value",JSONObject.of("$pw",2,"kind","request"));}
      if ("request.method".equals(method)) {return JSONObject.of("ok",true,"value","GET");}
      if ("route.fulfill".equals(method)) {
        JSONObject opts=request.getJSONObject("params").getJSONArray("args").getJSONObject(0);
        assertEquals(202,opts.getIntValue("status")); assertEquals("{\"seen\":\"GET\"}",opts.getString("body"));
        return JSONObject.of("ok",true);
      }
      assertEquals("page.goto",request.getString("method"));
      exchange.callback(JSONObject.of("id","route1","listener",true,"value",JSONObject.of("$pw",1,"kind","route")));
      return JSONObject.of("ok",true,"value","navigation completed");
    });
    assertTrue(result.toString(),result.getBooleanValue("ok"));
    assertEquals("navigation completed",result.getString("result"));
  }
}
