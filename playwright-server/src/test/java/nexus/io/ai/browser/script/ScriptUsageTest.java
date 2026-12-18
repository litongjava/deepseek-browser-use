package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.Page;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ScriptUsageTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private PlaywrightCall bridge(InvocationHandler handler, AtomicLong remaining) {
    Page page=(Page)Proxy.newProxyInstance(Page.class.getClassLoader(),new Class<?>[]{Page.class},handler);
    return new PlaywrightCall(() -> page,p -> p==page,123,remaining::get);
  }

  @Test public void guestRegexSelectsTypedOverloadsAndNestedOptionSetters() {
    int[] calls={0};
    PlaywrightCall bridge=bridge((proxy,method,args) -> {
      Object value=method.getName().equals("getByRole") ? ((Page.GetByRoleOptions)args[1]).name : args[0];
      assertTrue(method.toString(),value instanceof Pattern);
      Pattern p=(Pattern)value;
      assertEquals(Pattern.CASE_INSENSITIVE|Pattern.MULTILINE|Pattern.DOTALL,p.flags());
      assertTrue(p.matcher("first\nHELLO\nworld").find());
      calls[0]++; return null;
    },new AtomicLong(300000));
    JSONObject result=ScriptVM.execute(ScriptSchema.input(JSONObject.of("code","""
        const re=/^hello.world/ims;
        await page.getByText(re); await page.getByRole('button',{name:re}); await page.waitForURL(re);
        return true;
        """)),req -> JSONObject.of("ok",true,"value",bridge.execute(req.getString("method"),req.getJSONObject("params"))));
    assertTrue(result.toString(),result.getBooleanValue("result")); assertEquals(3,calls[0]);
  }

  @Test public void promiseMethodsWorkOnCallsThatReturnOrThrowAtOnce() {
    List<String> scripts=new ArrayList<>();
    PlaywrightCall bridge=bridge((proxy,method,args) -> {
      if (method.getName().equals("fill")) { throw new IllegalStateException("covered"); }
      if (method.getName().equals("evaluate")) { scripts.add(String.valueOf(args[0])); return null; }
      return "Title";
    },new AtomicLong(300000));
    JSONObject result=ScriptVM.execute(ScriptSchema.input(JSONObject.of("code","""
        const seen=[];
        seen.push(await page.fill("#a","x").catch(e => e.message.includes('covered') ? 'caught' : e.message));
        seen.push(await page.title().then(t => t + '!').catch(() => 'no').finally(() => seen.push('done')));
        await page.evaluate(() => fetch('/x').then(r => r.status));
        page.title().then(t => seen.concat(t))
        """)),req -> {
      try { return JSONObject.of("ok",true,"value",bridge.execute(req.getString("method"),req.getJSONObject("params"))); }
      catch (RuntimeException e) { return JSONObject.of("ok",false,"message",String.valueOf(e.getMessage())); }
    });
    assertEquals(result.toString(),"[\"caught\",\"done\",\"Title!\",\"Title\"]",result.getJSONArray("result").toString());
    assertTrue(scripts.toString(),scripts.get(0).contains("fetch('/x').then(") && !scripts.get(0).contains("async"));
  }

  @Test public void actionDefaultsLeaveExplicitWaitAndNavigationAlone() {
    AtomicLong remaining=new AtomicLong(300000);
    List<Double> timeouts=new ArrayList<>();
    PlaywrightCall bridge=bridge((proxy,method,args) -> {
      switch (method.getName()) {
        case "fill" -> timeouts.add(args.length==2 ? null : ((Page.FillOptions)args[2]).timeout);
        case "navigate","waitForSelector" -> assertEquals(1,args.length);
        case "setDefaultTimeout" -> assertEquals(22000.0,args[0]);
        default -> fail(method.toString());
      }
      return null;
    },remaining);
    JSONObject fill=JSONObject.of("args",JSONArray.of("#field","text"));
    bridge.execute("page.fill",fill);
    bridge.execute("page.fill",JSONObject.of("args",JSONArray.of("#field","text",JSONObject.of("timeout",12345))));
    remaining.set(500);
    bridge.execute("page.fill",fill);
    bridge.execute("page.goto",JSONObject.of("args",JSONArray.of("about:blank")));
    bridge.execute("page.waitForSelector",JSONObject.of("args",JSONArray.of("#field")));
    bridge.execute("page.setDefaultTimeout",JSONObject.of("args",JSONArray.of(22000)));
    bridge.execute("page.fill",fill);
    assertEquals(Arrays.asList(6500.0,12345.0,500.0,null),timeouts);
  }

  @Test public void waitUsesRemainingBudgetNotInitialTimeoutOrThirtySeconds() {
    AtomicLong remaining=new AtomicLong(91000);
    PlaywrightCall bridge=bridge((proxy,method,args) -> { assertEquals(90000.0,args[0]); return null; },remaining);
    JSONObject wait=JSONObject.of("args",JSONArray.of(90000));
    bridge.execute("page.waitForTimeout",wait);
    remaining.set(89000);
    try { bridge.execute("page.waitForTimeout",wait); fail("over budget"); }
    catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("89000 ms (remaining script timeout")); }
  }

  @Test public void freshAndReusedTaskDirectoriesReturnTheActualFile() throws Exception {
    Path root=folder.getRoot().toPath().resolve("data/123");
    Path first=ScriptArtifact.destination(root,"x.png","png");
    JSONObject a=ScriptArtifact.write(root,first,new byte[]{1});
    JSONObject b=ScriptArtifact.write(root,first,new byte[]{2,3});
    assertEquals(first.toString(),a.getString("path")); assertNotEquals(a.get("path"),b.get("path"));
    assertEquals(2,b.getIntValue("size")); assertEquals(64,b.getString("sha256").length());
    assertArrayEquals(new byte[]{1},Files.readAllBytes(first));
    assertArrayEquals(new byte[]{2,3},Files.readAllBytes(root.resolve(b.getString("relativePath"))));
    assertEquals(root.resolve("a/b/view.png"),ScriptArtifact.destination(root,"a/b/view.png","png"));
    assertTrue(Files.isDirectory(root.resolve("a/b")));
    for (String name:new String[]{"/tmp/x.png","a/../x.png","C:\\tmp\\x.png","x.pdf"}) {
      try { ScriptArtifact.destination(root,name,"png"); fail(name); }
      catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("relative .png path")); }
    }
  }

  @Test public void artifactsRejectLinkedParentBeforeCreatingChildren() throws Exception {
    Path root=folder.newFolder("task").toPath(), outside=folder.newFolder("outside").toPath();
    try { Files.createSymbolicLink(root.resolve("link"),outside); }
    catch (UnsupportedOperationException | java.io.IOException unsupported) { org.junit.Assume.assumeNoException(unsupported); }
    try { ScriptArtifact.destination(root,"link/sub/view.png","png"); fail("linked parent"); }
    catch (IllegalArgumentException expected) { assertFalse(Files.exists(outside.resolve("sub"))); }
  }
}
