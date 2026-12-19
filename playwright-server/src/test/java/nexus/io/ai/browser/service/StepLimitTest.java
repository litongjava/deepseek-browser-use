package nexus.io.ai.browser.service;

import static org.junit.Assert.*;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import nexus.io.ai.browser.script.PlaywrightCall;

public class StepLimitTest {
  private static String sleep(long ms) {
    try {
      Thread.sleep(ms);
      return "done";
    } catch (InterruptedException e) {
      throw new IllegalStateException("interrupted", e);
    }
  }

  @Test public void aCallWithoutAReplyEndsAndLeavesTheThreadUsable() {
    long start = System.nanoTime();
    try {
      StepLimit.run(200, "page.title", () -> sleep(30000));
      fail("The call must be stopped");
    } catch (IllegalStateException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("page.title got no reply within 0.2 s"));
    }
    assertTrue((System.nanoTime() - start) / 1_000_000 < 5000);
    assertFalse(Thread.currentThread().isInterrupted());
    assertEquals("done", StepLimit.run(5000, "page.title", () -> sleep(300)));
  }

  @Test public void anInterruptConsumedByAnEventHandlerIsRepeated() {
    AtomicInteger swallowed = new AtomicInteger();
    try {
      StepLimit.run(100, "page.title", () -> {
        try { Thread.sleep(30000); } catch (InterruptedException e) { swallowed.incrementAndGet(); }
        return sleep(30000);
      });
      fail("The call must be stopped");
    } catch (IllegalStateException e) {
      assertEquals(1, swallowed.get());
    }
  }

  @Test public void onlyCallsWithoutTheirOwnLimitAreBounded() {
    PlaywrightCall calls = new PlaywrightCall(() -> null, p -> true, () -> null, 1, () -> 1000);
    JSONObject none = JSONObject.of("args", new JSONArray());
    JSONObject timed = JSONObject.of("args", JSONArray.of("body", JSONObject.of("timeout", 120000)));
    assertTrue(calls.unbounded("page.title", none));
    assertTrue(calls.unbounded("page.evaluate", none));
    assertFalse(calls.unbounded("page.waitForTimeout", none));
    assertFalse(calls.unbounded("locator.click", timed));
  }

  @Test public void theConflictHintNamesUsableCommands() {
    String hint = PlaywrightService.separateBrowserHint();
    assertTrue(hint, hint.matches("(?s).*`dsb server start --port (\\d+)`.*`--base-url http://localhost:\\1`.*"));
    assertTrue(hint.length() < 170);
  }
}
