package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import com.alibaba.fastjson2.JSONArray;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.Test;

public class StrictMatchTest {
  private static final RuntimeException MANY=new RuntimeException(
      "strict mode violation: locator('private') resolved to 6 elements:\n1) <input value='private'>");

  private Locator locator(Supplier<Object> snapshot) {
    return (Locator)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Locator.class},(p,m,args)->{
      assertEquals("evaluateAll",m.getName());
      return snapshot.get();
    });
  }

  @Test public void boundedReadOnlyPreviewWithoutPrivateText() {
    AtomicInteger calls=new AtomicInteger();
    Locator l=locator(()->{
      calls.incrementAndGet();
      return List.of(Map.of("tag","button","text","保存","visible",true), Map.of("tag","a","text","Cancel","visible",false),
          Map.of("tag","div","text","token=private"), Map.of("tag","span","text","https://private"),
          Map.of("tag","div","text","five"), Map.of("tag","div","text","six"));
    });
    String msg=ScriptDiagnostic.failure("locator.click",l,new JSONArray(),MANY);
    assertEquals(1,calls.get());
    assertTrue(msg,msg.contains("6 matches") && msg.contains(".first()"));
    assertTrue(msg,msg.contains("<button> \"保存\" [visible]") && msg.contains("<a> \"Cancel\" [hidden]"));
    assertTrue(msg,msg.contains("five"));
    assertFalse(msg,msg.contains("private") || msg.contains("six"));
    assertEquals("several_matches",ScriptDiagnostic.reason(MANY));
  }

  @Test public void navigationPreservesOriginalErrorAndPageSelector() {
    Page page=(Page)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Page.class},(p,m,args)->{
      assertEquals("locator",m.getName());
      assertEquals("button",args[0]);
      return locator(()->{throw new IllegalStateException("page closed");});
    });
    String msg=ScriptDiagnostic.failure("page.click",page,JSONArray.of("button"),MANY);
    assertTrue(msg,msg.contains("6 matches") && msg.contains(".first()"));
    assertFalse(msg,msg.contains("private") || msg.contains("closed"));
  }
}
