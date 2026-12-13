package nexus.io.ai.browser.service;

import static org.junit.Assert.*;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import nexus.io.model.body.RespBodyVo;
import org.junit.Test;

public class ScriptNewTabHintTest {
  private static final String HINT = "await browserUse.newTab()";
  private static final String NO_PAGE = "No page for this task; start or attach first";
  private static final String MARKER = "synthetic-private-value";
  private final AtomicInteger actions = new AtomicInteger();

  private BrowserInstance task() {
    BrowserContext context = (BrowserContext) Proxy.newProxyInstance(BrowserContext.class.getClassLoader(),
        new Class<?>[] {BrowserContext.class}, (self, method, args) -> {
          if (method.getName().equals("newPage")) { actions.incrementAndGet(); }
          return null;
        });
    Page page = (Page) Proxy.newProxyInstance(Page.class.getClassLoader(), new Class<?>[] {Page.class},
        (self, method, args) -> {
          if (method.getName().equals("navigate")) { actions.incrementAndGet(); }
          return method.getName().equals("context") ? context : null;
        });
    return new BrowserInstance(42L, context, page, null, null);
  }

  private String failure(BrowserInstance task, String code, boolean sensitive, String method) {
    PlaywrightService browser = new PlaywrightService() {
      @Override public BrowserInstance getInstance(long id) { return task; }
    };
    RespBodyVo response = new ActionService(browser).execute(42L, "run_script",
        JSONObject.of("code", code, "sensitive", sensitive, "args", JSONObject.of("value", MARKER)));
    assertFalse(response.isOk());
    assertEquals(0, actions.get());
    String json = JSON.toJSONString(response);
    JSONObject data = JSONObject.parseObject(json).getJSONObject("data");
    assertEquals("SCRIPT_CALL_FAILED", data.getString("errorCode"));
    assertFalse(data.containsKey("callStep"));
    assertEquals(method, data.getJSONObject("failedStep").getString("method"));
    if (sensitive) {
      assertTrue(response.getMsg().contains("[redacted]"));
      assertFalse(json.contains("affects the shared browser"));
      assertFalse(json.contains("browserUse.args"));
      assertFalse(data.containsKey("state"));
    }
    assertFalse(json.contains(MARKER));
    return response.getMsg();
  }

  @Test public void scopeRefusalSuggestsTaskCommandWithoutOpeningAPage() {
    String message = failure(task(), "await context.newPage()", false, "context.newPage");
    assertTrue(message.contains(HINT));
  }

  @Test public void sensitiveRefusalKeepsRedactionAndOnlyAddsFixedAdvice() {
    String message = failure(task(), "await context.newPage(browserUse.args.value)", true, "context.newPage");
    assertEquals("[redacted] Use await browserUse.newTab() instead.", message);
  }

  @Test public void rethrowOfOriginalRefusalKeepsAdviceButNotArguments() {
    String message = failure(task(), """
        const ctx = await page.context();
        try { await ctx.newPage(browserUse.args.value) } catch (e) { throw e; }
        """, false, "context.newPage");
    assertTrue(message.contains(HINT));
  }

  @Test public void missingTaskAndOtherScopeErrorsDoNotSuggestNewTab() {
    assertEquals("[redacted] " + NO_PAGE, failure(null, "await context.newPage()", true, "context.newPage"));
    assertEquals(NO_PAGE, failure(null, "await context.newPage()", false, "context.newPage"));
    assertEquals("[redacted]", failure(task(), "await context.close()", true, "context.close"));
  }

  @Test public void missingPageSuggestsStartOrAttachOnceInEitherMode() {
    assertEquals(NO_PAGE, failure(null, "await page.title()", false, "page.title"));
    assertEquals("[redacted] " + NO_PAGE, failure(null, "await page.title()", true, "page.title"));
  }

  @Test public void rethrownMissingPageKeepsOnlyFixedAdvice() {
    String message = failure(null, """
        try { await page.title() } catch (e) { e.message = browserUse.args.value; throw e; }
        """, true, "page.title");
    assertEquals("[redacted] " + NO_PAGE, message);
  }

  @Test public void copiedMissingPageFailureDoesNotSuggestStartOrAttach() {
    String message = failure(null, """
        try { await page.title() } catch (e) {
          throw Object.assign(new Error('No page for this task; start or attach first'), {code:e.code, step:e.step});
        }
        """, true, "page.title");
    assertEquals("[redacted]", message);
  }

  @Test public void caughtRefusalDoesNotLabelAnotherErrorEvenWithCopiedStepAndCode() {
    String message = failure(task(), """
        try { await context.newPage() } catch (e) {
          throw Object.assign(new Error(browserUse.args.value), {code:e.code, step:e.step});
        }
        """, true, "context.newPage");
    assertEquals("[redacted]", message);
  }
}
