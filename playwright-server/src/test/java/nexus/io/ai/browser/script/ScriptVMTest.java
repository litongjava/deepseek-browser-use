package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class ScriptVMTest {
  private static JSONObject input(String code) {
    return JSONObject.of("code", code, "schema", JSONArray.of(JSONObject.of("method", "read")),
        "args", JSONObject.of("n", 17), "types", new JSONObject());
  }

  @Test public void branchesOnCallbackAndReturnsCompletion() {
    AtomicInteger calls = new AtomicInteger();
    JSONObject result = ScriptVM.execute(input("const n = await browserUse.read(); if (n !== browserUse.args.n) throw Error('wrong'); n*2"),
        request -> { calls.incrementAndGet(); return JSONObject.of("ok", true, "value", 17); });
    assertEquals(result.toString(), 34, result.getIntValue("result"));
    assertEquals(1, calls.get());
  }

  @Test public void browserUseAliasesShareIdentityAndUnknownMembersSuggestNames() {
    JSONObject in = input("""
        if (typeof dsb !== 'undefined') throw Error('obsolete global exposed');
        if (browserUse.getBrowserState !== browserUse.get_browser_state) throw Error('alias identity');
        try { browserUse.getBrowserStte } catch (e) { return e.message }
        throw Error('unknown member accepted');
        """);
    in.put("schema", JSONArray.of(JSONObject.of("method", "get_browser_state")));
    JSONObject out = ScriptVM.execute(in, request -> { throw new AssertionError("unexpected browser call"); });
    assertTrue(out.toString(), out.getBooleanValue("ok"));
    assertTrue(out.toString(), out.getString("result").contains("did you mean getBrowserState"));
  }

  @Test public void timerOrderCancellationAndLifetime() {
    JSONObject out=ScriptVM.execute(input("""
        const events=[];
        const id=setTimeout(()=>events.push('cancelled'),0); clearTimeout(id);
        setTimeout(()=>browserUse.read(),60000);
        setTimeout(v=>events.push(v),0,1);
        await new Promise(resolve=>setTimeout(resolve,30));
        return events;
        """),request -> { throw new AssertionError("callback after return"); });
    assertEquals(out.toString(),"[1]",out.getString("result"));
    JSONObject over=ScriptVM.execute(input("await new Promise(r=>setTimeout(r,5000))").fluentPut("timeoutMs",2000),null);
    assertFalse(over.getBooleanValue("ok"));
    assertTrue(over.toString(),over.getString("message").contains("remaining script timeout"));
  }

  @Test public void interruptCancelsTimerBeforeCallback() throws Exception {
    CountDownLatch pending=new CountDownLatch(1);
    AtomicInteger calls=new AtomicInteger();
    Thread worker=new Thread(() -> {
      try {
        ScriptVM.execute(input("await browserUse.read(); await new Promise(r=>setTimeout(r,60000)); await browserUse.read()"), request -> {
          calls.incrementAndGet(); pending.countDown(); return JSONObject.of("ok",true);
        });
      } catch (RuntimeException cancelled) { /* VM interrupted. */ }
    });
    worker.setDaemon(true); worker.start();
    assertTrue(pending.await(15,TimeUnit.SECONDS));
    worker.interrupt(); worker.join(3000);
    assertFalse(worker.isAlive()); assertEquals(1,calls.get());
  }

  @Test public void interruptStopsGuestWithoutFurtherCallbacks() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    Thread worker = new Thread(() -> {
      try {
        ScriptVM.execute(input("await browserUse.read(); for (;;) {}"), request -> {
          started.countDown(); return JSONObject.of("ok", true);
        });
      } catch (RuntimeException expected) { /* Interpreter interrupted. */ }
    });
    worker.setDaemon(true);
    worker.start();
    assertTrue("guest entered loop", started.await(15, TimeUnit.SECONDS));
    worker.interrupt();
    worker.join(3000);
    assertFalse("guest worker stopped", worker.isAlive());
  }
}
