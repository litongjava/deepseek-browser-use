package nexus.io.ai.browser.service;

import static org.junit.Assert.*;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import com.jfinal.kit.Kv;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;

public class ResponseCorrelationTest {
  private Request request() {
    return request("same-body");
  }

  private Request request(String postData) {
    return (Request) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Request.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "method" -> "POST";
          case "url" -> "http://localhost/query";
          case "resourceType" -> "fetch";
          case "postData" -> postData;
          default -> throw new AssertionError(method.getName());
        });
  }

  private Response response(Request request, java.util.function.Supplier<String> body) {
    return (Response) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Response.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "request" -> request;
          case "status" -> 200;
          case "text" -> body.get();
          default -> throw new AssertionError(method.getName());
        });
  }

  @Test public void captureRunsOnCallerThreadAndOnlyOnce() throws Exception {
    Thread caller = Thread.currentThread();
    AtomicReference<Thread> reader = new AtomicReference<>();
    AtomicInteger reads = new AtomicInteger();
    CountDownLatch read = new CountDownLatch(1);
    BrowserInstance.RecordedResponse recorded = new BrowserInstance.RecordedResponse(response(request(), () -> {
      reads.incrementAndGet();
      reader.set(Thread.currentThread());
      read.countDown();
      return "x".repeat(ResponseBodyCache.maxChars() + 1);
    }), 0, Kv.by("resourceType", "fetch"));
    ResponseBodyCache.capture(recorded);
    assertTrue(read.await(2, TimeUnit.SECONDS));
    assertSame("响应体读取不能在后台线程驱动 Playwright", caller, reader.get());
    assertTrue(recorded.bodyCaptured);
    assertTrue(recorded.bodyTruncated);
    assertEquals(ResponseBodyCache.maxChars(), recorded.body.length());
    ResponseBodyCache.capture(recorded);
    assertEquals(1, reads.get());
  }

  @Test public void requestsFinishingDuringABodyReadAreQueuedNotNested() {
    BrowserInstance inst = new BrowserInstance(1, null, null, null, null);
    AtomicInteger made = new AtomicInteger();
    AtomicInteger depth = new AtomicInteger();
    java.util.List<BrowserInstance.RecordedResponse> all = new java.util.ArrayList<>();
    AtomicReference<Runnable> finishNext = new AtomicReference<>();
    finishNext.set(() -> {
      BrowserInstance.RecordedResponse recorded = new BrowserInstance.RecordedResponse(response(request(), () -> {
        assertEquals("A body read must never start inside another one", 1, depth.incrementAndGet());
        if (made.get() < 20000) { finishNext.get().run(); }
        depth.decrementAndGet();
        return "ok";
      }), 0, Kv.by("resourceType", "fetch"));
      made.incrementAndGet();
      all.add(recorded);
      PlaywrightService.captureFinished(inst, recorded);
    });
    finishNext.get().run();
    assertEquals(20000, all.size());
    assertTrue(all.stream().allMatch(r -> "ok".equals(r.body)));
    assertFalse(inst.capturing);
  }

  @Test public void cacheFailureIsReportedWithoutEscapingCallback() {
    BrowserInstance.RecordedResponse recorded = new BrowserInstance.RecordedResponse(response(request(), () -> {
      throw new PlaywrightException("body unavailable");
    }), 0, Kv.by("resourceType", "xhr"));
    ResponseBodyCache.capture(recorded);
    assertTrue(recorded.bodyCaptured);
    assertNull(recorded.body);
    assertTrue(recorded.bodyCaptureError.contains("body unavailable"));
  }

  @Test public void missingCorrelationIsExplicitAndNeverStealsSameUrlRequest() {
    BrowserInstance inst = new BrowserInstance(1, null, null, null, null);
    Request pending = request();
    Kv entry = Kv.by("requestId", "original").set("url", pending.url()).set("method", pending.method());
    inst.requests.add(entry);
    inst.requestIndex.put(pending, entry);
    inst.inflight.incrementAndGet();
    Response orphan = response(request(), () -> "orphan");
    BrowserInstance.RecordedResponse missed = PlaywrightService.recordResponse(inst, orphan);
    assertEquals(true, missed.request.get("correlationMissed"));
    assertEquals("none", missed.request.getStr("correlatedBy"));
    assertNotEquals("original", missed.request.getStr("requestId"));
    assertEquals(1, inst.inflight.get());
    assertNull(entry.get("status"));
    assertSame(missed, PlaywrightService.recordResponse(inst, orphan));
    assertEquals(2, inst.requests.size());
    assertEquals(1, inst.recentResponses.size());

    Response actual = response(pending, () -> "actual");
    BrowserInstance.RecordedResponse matched = PlaywrightService.recordResponse(inst, actual);
    assertEquals("original", matched.request.getStr("requestId"));
    assertEquals(false, matched.request.get("correlationMissed"));
    assertEquals(200, entry.getInt("status").intValue());
    assertNotNull(entry.get("respondedAt"));
    assertEquals(0, inst.inflight.get());
    assertSame(matched, PlaywrightService.recordResponse(inst, actual));
    assertEquals(0, inst.inflight.get());
    assertEquals(2, inst.requests.size());
  }

  @Test public void recordedPostDataMasksCredentialsBeforeAnyOutput() {
    BrowserInstance inst = new BrowserInstance(1, null, null, null, null);
    String body = "{\"id\":\"deepseek\",\"apiKey\":\"sk-test-1234567890abcdef\",\"baseUrl\":\"https://api.example.test\"}";
    BrowserInstance.RecordedResponse recorded = PlaywrightService.recordResponse(inst, response(request(body), () -> "{}"));
    String postData = recorded.request.getStr("postData");
    assertFalse(postData.contains("sk-test-1234567890abcdef"));
    assertTrue(postData.contains("\"baseUrl\":\"https://api.example.test\""));
    assertEquals(true, recorded.request.get("postDataRedacted"));
    assertEquals(body.length(), recorded.request.getInt("postDataLength").intValue());
    assertFalse(inst.requests.toString().contains("sk-test-1234567890abcdef"));
    BrowserInstance.RecordedResponse plain = PlaywrightService.recordResponse(inst, response(request("same-body"), () -> "{}"));
    assertEquals("same-body", plain.request.getStr("postData"));
    assertNull(plain.request.get("postDataRedacted"));
  }
}
