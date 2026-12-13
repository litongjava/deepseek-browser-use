package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import java.util.regex.Pattern;

/** Listeners are removed with the exact Consumer used to register them, also on failure. */
public final class ScriptEvents implements AutoCloseable {
  private record Subscription(Page page,String event,Runnable remove) {}
  private final Map<String,Subscription> subscriptions=new HashMap<>();
  private record Popup(Page source,AtomicReference<Page> opened,Consumer<Page> listener,long deadline) {}
  private final Map<Integer,Popup> popups=new HashMap<>();
  private int serial;
  private final ScriptExchange exchange;
  private final PlaywrightCall bridge;
  private final Set<Page> dialogPages;
  private final BooleanSupplier ownsThread;
  public ScriptEvents(ScriptExchange exchange,PlaywrightCall bridge,Set<Page> dialogPages,BooleanSupplier ownsThread) {
    this.exchange=exchange; this.bridge=bridge; this.dialogPages=dialogPages; this.ownsThread=ownsThread;
  }
  /** Register synchronously, pump on await. Never observe context-wide events in a shared browser. */
  public Object popup(Page page,JSONObject args,long remaining) {
    if (!args.containsKey("watch")) {
      long timeout=args.getLongValue("timeout",30000);
      if (timeout<0) { throw new IllegalArgumentException("Expected nonnegative popup timeout"); }
      AtomicReference<Page> opened=new AtomicReference<>();
      long deadline=System.nanoTime()+Math.min(remaining,timeout==0?remaining:timeout)*1_000_000L;
      Consumer<Page> listener=p -> { if (System.nanoTime()<=deadline) { opened.compareAndSet(null,p); } };
      page.onPopup(listener);
      popups.put(++serial,new Popup(page,opened,listener,deadline));
      return serial;
    }
    Popup popup=popups.remove(args.getIntValue("watch"));
    if (popup==null) { throw new IllegalArgumentException("Expired popup wait"); }
    try {
      if (popup.opened.get()==null) {
        long left=(popup.deadline-System.nanoTime())/1_000_000;
        if (left<=0) { throw new IllegalArgumentException("Timeout waiting for page popup"); }
        popup.source.waitForCondition(() -> popup.opened.get()!=null, new Page.WaitForConditionOptions().setTimeout(left));
      }
      return bridge.ref(popup.opened.get());
    } finally { popup.source.offPopup(popup.listener); }
  }

  public void change(Page page,String op,Object matcher,String key) {
    if (op.equals("off") || op.equals("unroute")) { remove(key); return; }
    String event=op.equals("route") ? "route" : (String)matcher;
    boolean once=op.equals("once");
    Consumer<Object> send=value -> exchange.event(ownsThread.getAsBoolean(),() -> {
      if (!subscriptions.containsKey(key)) { discard(value); return; }
      if (once) { remove(key); }
      try { exchange.callback(JSONObject.of("id",key,"listener",true,"value",bridge.ref(value))); }
      finally { bridge.finishCallback(value); }
    }, () -> discard(value));
    Runnable remove=switch(event) {
      case "route" -> {
        if (!op.equals("route")) { throw new IllegalArgumentException("Use page.route to register a route"); }
        if (matcher instanceof String glob) { yield listen(c -> page.route(glob,c), c -> page.unroute(glob,c),(Route r) -> send.accept(r)); }
        Pattern pattern=PlaywrightArguments.pattern(matcher);
        yield listen(c -> page.route(pattern,c), c -> page.unroute(pattern,c),(Route r) -> send.accept(r));
      }
      case "console" -> listen(page::onConsoleMessage,page::offConsoleMessage,send);
      case "request" -> listen(page::onRequest,page::offRequest,send);
      case "response" -> listen(page::onResponse,page::offResponse,send);
      case "dialog" -> listen(page::onDialog,page::offDialog,send);
      case "download" -> listen(page::onDownload,page::offDownload,send);
      default -> throw new IllegalArgumentException("Expected console, request, response, dialog or download");
    };
    subscriptions.put(key,new Subscription(page,event,remove));
    if (event.equals("dialog")) { dialogPages.add(page); }
  }
  private static <T> Runnable listen(Consumer<Consumer<T>> on,Consumer<Consumer<T>> off,Consumer<? super T> send) {
    Consumer<T> listener=send::accept; on.accept(listener); return () -> off.accept(listener);
  }
  private static void discard(Object value) {
    if (value instanceof Route route) { route.abort(); }
    else if (value instanceof Dialog dialog) { dialog.dismiss(); }
  }
  private void remove(String key) {
    Subscription s=subscriptions.remove(key);
    if (s!=null) {
      s.remove.run();
      if (s.event.equals("dialog") && subscriptions.values().stream().noneMatch(x -> x.page==s.page && x.event.equals("dialog"))) {
        dialogPages.remove(s.page);
      }
    }
  }
  public void close() {
    for (Popup p:popups.values()) { p.source.offPopup(p.listener); }
    popups.clear();
    List.copyOf(subscriptions.keySet()).forEach(this::remove);
  }
}
