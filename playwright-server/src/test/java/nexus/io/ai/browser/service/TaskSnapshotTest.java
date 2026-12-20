package nexus.io.ai.browser.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.jfinal.kit.Kv;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;

public class TaskSnapshotTest {
  private static <T> T unavailable(Class<T> type) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
      return switch (method.getName()) {
        case "hashCode" -> System.identityHashCode(proxy);
        case "equals" -> proxy == args[0];
        default -> throw new AssertionError("Task query touched the driver: " + method.getName());
      };
    }));
  }

  @Test
  public void listingDoesNotNeedTheCommandLockOrRenderer() throws Exception {
    Page first = unavailable(Page.class);
    BrowserInstance task = new BrowserInstance(81, unavailable(BrowserContext.class), first, null, null);
    task.pages.add(first);
    task.observePage(first, "about:blank", "first");
    task.inflight.incrementAndGet();
    task.commandLock.lock();
    try {
      Kv info = CompletableFuture.supplyAsync(() -> PlaywrightService.taskInfo(task)).get(2, TimeUnit.SECONDS);
      assertEquals("about:blank", info.getStr("url"));
      assertEquals("first", info.getStr("title"));
      assertEquals(1, info.getInt("tabCount").intValue());
      assertEquals(1, info.getInt("inflight").intValue());
      assertTrue(info.getBoolean("pageSnapshot"));
    } finally {
      task.commandLock.unlock();
    }
  }

  @Test
  public void tabsDoNotShareSnapshotsOrResurrectOnLateEvents() {
    Page first = unavailable(Page.class);
    Page second = unavailable(Page.class);
    BrowserInstance task = new BrowserInstance(82, unavailable(BrowserContext.class), first, null, null);
    task.pages.add(first);
    task.pages.add(second);
    task.observePage(first, "about:blank", "first");
    task.observePage(second, "about:blank", "second");
    task.pages.add(first);
    assertEquals("first", task.currentSnapshot().title());
    task.page = second;
    assertEquals("second", task.currentSnapshot().title());
    task.pages.retainAll(Set.of(first));
    task.observePage(second, "about:blank", "late");
    assertEquals("", task.currentSnapshot().title());
    assertEquals(1, task.pages.size());
    task.pages.clear();
    task.page = null;
    assertEquals(0, PlaywrightService.taskInfo(task).getInt("tabCount").intValue());
  }
}
