package nexus.io.ai.browser.script;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Function;
import com.alibaba.fastjson2.JSONObject;

/** Keep Playwright on its owning thread. During a routed request the guest may reply to the callback. */
public final class ScriptExchange {
  private record Call(JSONObject request, CompletableFuture<JSONObject> reply) {}
  private final LinkedBlockingQueue<Call> calls = new LinkedBlockingQueue<>(2);
  private Call active;
  private volatile boolean closed;
  private Function<JSONObject,JSONObject> dispatch;
  private int lines;

  public JSONObject stopped(Throwable error) {
    return ScriptDiagnostic.stopped(error,"dispatch",active==null ? null : active.request,lines);
  }
  private record Event(Runnable deliver,Runnable discard) {}
  private final LinkedBlockingQueue<Event> pending=new LinkedBlockingQueue<>(256);

  /** Another shared-driver task can pump an event. Never run guest code on that task's stack. */
  void event(boolean ownsThread,Runnable deliver,Runnable discard) {
    if (ownsThread && !closed && active!=null && active.request!=null) { deliver.run(); return; }
    synchronized (pending) {
      if (!closed && pending.offer(new Event(deliver,discard))) { return; }
    }
    discard.run();
  }

  private JSONObject fromGuest(JSONObject request) {
    if (closed) { throw new IllegalStateException("Script closed"); }
    Call call = new Call(request,new CompletableFuture<>());
    try { calls.put(call); return call.reply.get(); }
    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("Script cancelled",e); }
    catch (ExecutionException e) { throw new IllegalStateException(e.getCause()); }
  }

  private Call take() {
    try { return calls.take(); }
    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("Script cancelled",e); }
  }

  public JSONObject callback(JSONObject event) {
    if (active == null || closed) { throw new IllegalStateException("Callback outside a script action"); }
    active.reply.complete(JSONObject.of("event",event));
    active = take();
    while (event.getBooleanValue("listener") && active.request != null && !"callback".equals(active.request.getString("kind"))) {
      JSONObject value=dispatch.apply(active.request);
      active.reply.complete(value);
      active=take();
    }
    if (active.request==null || !"callback".equals(active.request.getString("kind"))) { throw new IllegalStateException("Callback ended before completion"); }
    return active.request.getJSONObject("params");
  }

  public JSONObject run(JSONObject input, Function<JSONObject,JSONObject> execute) {
    dispatch=execute;
    lines=ScriptDiagnostic.lines(input);
    Thread guest = Thread.ofPlatform().daemon().name("browser-script-quickjs").unstarted(() -> {
      JSONObject result;
      try { result = ScriptVM.execute(input,this::fromGuest); }
      catch (RuntimeException | StackOverflowError e) { result = ScriptDiagnostic.stopped(e,"engine",null,lines); }
      if (!closed) { calls.offer(new Call(null,CompletableFuture.completedFuture(result))); }
    });
    guest.start();
    try {
      for (;;) {
        active = take();
        if (active.request == null) { return active.reply.join(); }
        JSONObject request=active.request;
        Event event;
        while ((event=pending.poll())!=null) { event.deliver.run(); }
        JSONObject value = execute.apply(request);
        if (active.request == null) { return active.reply.join(); }
        active.reply.complete(value);
        active = null;
      }
    } finally {
      synchronized (pending) { closed = true; }
      guest.interrupt();
      boolean interrupted = Thread.interrupted();
      while (guest.isAlive()) {
        try { guest.join(); } catch (InterruptedException e) { interrupted = true; }
      }
      if (interrupted) { Thread.currentThread().interrupt(); }
      Event event; while ((event=pending.poll())!=null) { event.discard.run(); }
    }
  }
}
