package nexus.io.ai.browser.service;

import static org.junit.Assert.*;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;

import org.junit.After;
import org.junit.Test;

import com.alibaba.fastjson2.JSONObject;
import com.google.gson.JsonObject;
import com.jfinal.kit.Kv;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;

import nexus.io.model.body.RespBodyVo;

public class AttachReplaceTest {
  private static final long TASK = 980731L;
  private static final long OTHER = 980732L;
  private Connection next;
  private final PlaywrightService service = new PlaywrightService() {
    @Override Browser connectExternal(String endpoint) {
      if (next == null) {
        throw new IllegalStateException("connection refused");
      }
      return next.browser;
    }
  };
  private final ActionService commands = new ActionService(service);

  @After public void cleanup() {
    for (long id : List.of(TASK, OTHER)) {
      if (service.getInstance(id) != null) {
        service.close(id);
      }
    }
  }

  private Connection bind(long id, String target) {
    next = new Connection(target);
    RespBodyVo result = service.attach(id, "endpoint", null, null, false);
    assertTrue(result.getMsg(), result.isOk());
    return next;
  }

  private RespBodyVo replace() {
    return commands.execute(TASK, "attach", JSONObject.of("endpoint", "endpoint", "replace", true));
  }

  @Test public void validatesReplaceAndRefusesImplicitOrManagedReplacement() {
    Connection original = bind(TASK, "old");
    BrowserInstance current = service.getInstance(TASK);
    next = null;
    RespBodyVo invalid = commands.execute(TASK, "attach", JSONObject.of("endpoint", "endpoint", "replace", "true"));
    assertTrue(invalid.getMsg(), invalid.getMsg().contains("INVALID_PARAMS"));
    for (JSONObject args : List.of(JSONObject.of("endpoint", "endpoint"), JSONObject.of("endpoint", "endpoint", "replace", false))) {
      RespBodyVo refusal = commands.execute(TASK, "attach", args);
      assertTrue(refusal.getMsg(), refusal.getMsg().contains("TASK_ALREADY_EXISTS"));
      assertTrue(refusal.getMsg().contains("replace:true"));
      assertTrue(refusal.getMsg().contains("close"));
      assertTrue(refusal.getMsg().contains("new script"));
    }
    current.externalBrowser = null;
    try {
      RespBodyVo refusal = replace();
      assertTrue(refusal.getMsg(), refusal.getMsg().contains("TASK_ALREADY_EXISTS"));
      assertTrue(refusal.getMsg().contains("managed"));
      assertFalse(refusal.getMsg().contains("replace:true"));
      assertSame(current, service.getInstance(TASK));
      assertEquals(0, original.disconnects);
    } finally {
      current.externalBrowser = original.browser;
    }
  }

  @Test public void replacesOnlyThisTaskEvenWhenOldConnectionIsDead() {
    Connection old = bind(TASK, "old");
    BrowserInstance original = service.getInstance(TASK);
    Connection other = bind(OTHER, "other");
    old.dead = true;
    next = new Connection("new");
    RespBodyVo result = replace();
    assertTrue(result.getMsg(), result.isOk());
    Kv data = (Kv) result.getData();
    assertEquals(Boolean.TRUE, data.get("replaced"));
    assertTrue(data.getStr("hint").contains("new script"));
    assertEquals("new", ((Kv) data.get("environmentIdentity")).getStr("targetId"));
    assertTrue(original.detached);
    assertTrue(original.listenerCleanup.isEmpty());
    assertTrue(original.pages.isEmpty());
    assertEquals(0, old.listeners);
    assertEquals(1, old.disconnects);
    assertSame(next.browser, service.getInstance(TASK).externalBrowser);
    assertSame(other.browser, service.getInstance(OTHER).externalBrowser);
    assertEquals(0, other.disconnects);
    assertEquals(0, next.disconnects);
  }

  @Test public void scriptRoutesAreRemovedOnceBeforeDisconnect() {
    Connection old = bind(TASK, "old");
    int listeners = old.listeners;
    String subscribe = "page.on('console', () => {}); await page.route('**/test', r => r.abort());";
    RespBodyVo normal = commands.execute(TASK, "run_script", JSONObject.of("code", subscribe));
    assertTrue(normal.getMsg(), normal.isOk());
    assertEquals(1, old.unroutes);
    assertEquals(listeners, old.listeners);
    next = new Connection("new");
    RespBodyVo result = commands.execute(TASK, "run_script", JSONObject.of("code", subscribe + """
        const r=await browserUse.attach({endpoint:'endpoint', replace:true});
        try { await page.title(); } catch (e) { return r.data.replaced && e.message.includes('new script'); }
        return false;
        """));
    assertTrue(result.getMsg(), result.isOk());
    assertEquals(Boolean.TRUE, ((Kv) result.getData()).get("result"));
    assertEquals(2, old.unroutes);
    assertEquals(0, old.listeners);
    assertEquals(1, old.disconnects);
    assertSame(next.browser, service.getInstance(TASK).externalBrowser);
  }

  @Test public void failedCandidatesLeaveOldBindingAndListenersIntact() {
    Connection old = bind(TASK, "old");
    int listeners = old.listeners;
    assertTrue(listeners > 0);
    next = null;
    assertTrue(replace().getMsg().contains("EXTERNAL_ATTACH_FAILED"));
    next = new Connection("many");
    next.pages = List.of(next.page, next.page);
    assertTrue(replace().getMsg().contains("EXTERNAL_TARGET_AMBIGUOUS"));
    assertEquals(1, next.disconnects);
    next = new Connection("none");
    next.pages = List.of();
    assertTrue(replace().getMsg().contains("EXTERNAL_TARGET_NOT_FOUND"));
    assertEquals(1, next.disconnects);
    next = new Connection("dead");
    next.dead = true;
    assertTrue(replace().getMsg().contains("EXTERNAL_TARGET_CLOSED"));
    assertEquals(0, next.listeners);
    assertEquals(1, next.disconnects);
    assertSame(old.browser, service.getInstance(TASK).externalBrowser);
    assertEquals(listeners, old.listeners);
    assertEquals(0, old.disconnects);
  }

  @Test public void concurrentCloseDoesNotResurrectTask() {
    Connection old = bind(TASK, "old");
    next = new Connection("candidate");
    next.onTitle = () -> service.close(TASK);
    assertTrue(replace().getMsg().contains("TASK_CHANGED"));
    assertNull(service.getInstance(TASK));
    assertEquals(1, old.disconnects);
    assertEquals(1, next.disconnects);
    assertEquals(0, next.listeners);
  }

  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
  }

  private static final class Connection {
    final Browser browser;
    final Page page;
    List<Page> pages;
    boolean dead;
    int listeners;
    int disconnects;
    int unroutes;
    Runnable onTitle = () -> {};

    Connection(String target) {
      JsonObject info = new JsonObject();
      info.addProperty("targetId", target);
      info.addProperty("type", "page");
      JsonObject response = new JsonObject();
      response.add("targetInfo", info);
      CDPSession session = proxy(CDPSession.class, (self, method, args) -> method.getName().equals("send") ? response : null);
      BrowserContext context = proxy(BrowserContext.class, (self, method, args) -> switch (method.getName()) {
        case "pages" -> pages;
        case "newCDPSession" -> session;
        default -> throw new AssertionError(method);
      });
      page = proxy(Page.class, (self, method, args) -> {
        String name = method.getName();
        if (name.startsWith("on") || name.startsWith("off")) {
          listeners += name.startsWith("on") ? 1 : -1;
          return null;
        }
        return switch (name) {
          case "hashCode" -> System.identityHashCode(self);
          case "equals" -> self == args[0];
          case "url" -> "app://" + target;
          case "title" -> { onTitle.run(); yield target; }
          case "route" -> null;
          case "unroute" -> {
            assertEquals("route cleanup after disconnect", 0, disconnects);
            unroutes++;
            yield null;
          }
          case "context" -> context;
          case "isClosed" -> dead;
          default -> throw new AssertionError(method);
        };
      });
      pages = List.of(page);
      browser = proxy(Browser.class, (self, method, args) -> switch (method.getName()) {
        case "contexts" -> List.of(context);
        case "isConnected" -> !dead;
        case "version" -> "test";
        case "close" -> {
          disconnects++;
          if (dead) {
            throw new IllegalStateException("already disconnected");
          }
          yield null;
        }
        default -> throw new AssertionError(method);
      });
    }
  }
}
