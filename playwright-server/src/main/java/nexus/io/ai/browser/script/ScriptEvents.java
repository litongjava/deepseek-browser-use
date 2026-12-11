package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.*;
import java.util.*;
import java.util.function.*;
import java.util.regex.Pattern;

/** Listeners are removed with the exact Consumer used to register them, also on failure. */
public final class ScriptEvents implements AutoCloseable {
  private record Subscription(Page page,String event,Runnable remove) {}
  private final Map<String,Subscription> subscriptions=new HashMap<>();
  private final ScriptExchange exchange;
  private final PlaywrightCall bridge;
  private final Set<Page> dialogPages;
  private final BooleanSupplier ownsThread;
  public ScriptEvents(ScriptExchange exchange,PlaywrightCall bridge,Set<Page> dialogPages,BooleanSupplier ownsThread) {
    this.exchange=exchange; this.bridge=bridge; this.dialogPages=dialogPages; this.ownsThread=ownsThread;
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
  public void close() { List.copyOf(subscriptions.keySet()).forEach(this::remove); }
}
