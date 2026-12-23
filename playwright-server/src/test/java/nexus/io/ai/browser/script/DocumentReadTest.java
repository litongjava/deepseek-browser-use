package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import com.alibaba.fastjson2.*;
import com.microsoft.playwright.*;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class DocumentReadTest {
  @Test public void largeReplyNamesOnlyTheCurrentCall() {
    JSONObject input=ScriptSchema.input(JSONObject.of("code","await page.title();\nreturn await page.evaluate('secret-content', {private:1});"));
    JSONObject result=new ScriptExchange().run(input,call -> JSONObject.of("ok",true,"value",
        "page.title".equals(call.getString("method")) ? "ok" : "x".repeat(1<<20)));
    JSONObject cause=result.getJSONObject("cause");
    assertEquals(result.toString(),"reply",cause.getString("phase"));
    assertEquals("message_too_large",cause.getString("reason"));
    assertEquals("page.evaluate",cause.getString("method"));
    assertEquals(result.toString(),2,cause.getIntValue("line"));
    assertEquals(JSONArray.of("string","object"),cause.getJSONArray("argumentTypes"));
    assertFalse(result.toString().contains("secret-content"));
  }

  @Test public void largeResultDoesNotBlameLastAction() {
    JSONObject result=new ScriptExchange().run(ScriptSchema.input(JSONObject.of("code",
        "await page.click('#secret'); return 'x'.repeat(1048576)")),call -> JSONObject.of("ok",true));
    assertEquals(result.toString(),"result",result.getJSONObject("cause").getString("phase"));
    assertFalse(result.toString().contains("click"));
    assertFalse(ScriptDiagnostic.stopped(new IllegalArgumentException("secret"),"dispatch",
        JSONObject.of("method","page.secret","line",8),1).toString().contains("secret"));
  }

  private static <T> T stub(Class<T> api,java.util.function.Function<String,Object> call) {
    return api.cast(Proxy.newProxyInstance(api.getClassLoader(),new Class<?>[]{api},(o,m,a)->call.apply(m.getName())));
  }

  @Test public void staleWaitDoesNotReadNewDocumentOrRepeatWait() {
    AtomicInteger waits=new AtomicInteger(),disposed=new AtomicInteger();
    JSHandle document=stub(JSHandle.class,m -> m.equals("dispose") ? disposed.incrementAndGet() : false);
    Frame frame=stub(Frame.class,m -> m.equals("isDetached") ? false : document);
    Page page=stub(Page.class,m -> frame);
    Locator loc=stub(Locator.class,m -> switch(m) {
      case "page" -> page;
      case "waitFor" -> { waits.incrementAndGet(); throw new TimeoutError("waiting for target"); }
      default -> throw new AssertionError(m);
    });
    PlaywrightCall call=new PlaywrightCall(()->page,p->true,()->page,1,()->20000);
    JSONObject params=JSONObject.of("id",call.ref(loc).get("$pw"),"args",new JSONArray());
    try { call.execute("locator.boundingBox",params,()->fail("unexpected dispatch")); fail(); }
    catch (DocumentRead.Changed changed) { assertEquals("page_changed",ScriptDiagnostic.reason(changed)); }
    assertEquals(1,waits.get()); assertEquals(1,disposed.get());
    assertFalse(DocumentRead.supports("waitFor",new JSONArray()));
    assertFalse(DocumentRead.supports("click",new JSONArray()));
  }
}
