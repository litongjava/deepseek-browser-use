package nexus.io.ai.browser.script;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import nexus.io.ai.browser.util.CredentialRedactor;
import nexus.io.ai.browser.service.PlaywrightService;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.*;

/** Exact request/response handles are scoped to one invocation, never looked up by URL alone. */
public final class ScriptNetwork implements AutoCloseable {
  private record Watch(Page page,ArrayDeque<JSONObject> pending,Runnable remove) {}
  private record Rule(Page page,String pattern,Consumer<Route> handler) {}
  private final Supplier<Page> currentPage;
  private final BooleanSupplier startRecorder;
  private final Function<Response,String> requestId;
  private final Function<String,String> readBody;
  private final ScriptExchange exchange;
  private final Map<Integer,Watch> watches = new HashMap<>();
  private final Map<Integer,Rule> routes = new HashMap<>();
  private int serial;
  public ScriptNetwork(Supplier<Page> currentPage, ScriptExchange exchange, BooleanSupplier startRecorder,
      Function<Response,String> requestId, Function<String,String> readBody) {
    this.currentPage=currentPage; this.exchange=exchange; this.startRecorder=startRecorder;
    this.requestId=requestId; this.readBody=readBody;
  }

  public Object apply(String op,JSONObject args) {
    if ("body".equals(op)) { return readBody.apply(args.getString("id")); }
    int id=args.getIntValue("id");
    return switch (op) {
      case "begin" -> begin(args.getBooleanValue("response"));
      case "end" -> { Watch w=watches.remove(id); if (w!=null) { w.remove.run(); } yield null; }
      case "next" -> {
        Watch w=watches.get(id); if(w==null){throw new IllegalArgumentException("Expired network wait");}
        double timeout=args.getDoubleValue("timeout");
        if (timeout<=0) {throw new IllegalArgumentException("Network wait timeout");}
        w.page.waitForCondition(() -> !w.pending.isEmpty(),new Page.WaitForConditionOptions().setTimeout(Math.min(timeout,900000)));
        JSONArray events=new JSONArray(); while(!w.pending.isEmpty()){events.add(w.pending.remove());} yield events;
      }
      case "route" -> { addRoute(id,args.getString("pattern")); yield null; }
      case "unroute" -> { Rule r=routes.remove(id); if(r!=null){r.page.unroute(r.pattern,r.handler);} yield null; }
      default -> throw new IllegalArgumentException("Unsupported network call: "+op);
    };
  }

  private static JSONObject headers(Map<String,String> values) {
    JSONObject result = new JSONObject();
    values.forEach((k,v) -> result.put(k, CredentialRedactor.secretKey(k) ? "[redacted]" : v));
    return result;
  }
  private static JSONObject request(Request r) {
    return JSONObject.of("url",r.url(),"method",r.method(),"headers",headers(r.headers()),"resourceType",r.resourceType());
  }
  private int begin(boolean response) {
    if (!startRecorder.getAsBoolean()) { throw new IllegalStateException("Network recording disabled"); }
    Page page=currentPage.get();
    int id=++serial;
    ArrayDeque<JSONObject> queue=new ArrayDeque<>();
    if(response){
      Consumer<Response> listener=r->{
        offer(queue,JSONObject.of("id",requestId.apply(r),"url",r.url(),"status",r.status(),"headers",headers(r.headers()),"request",request(r.request())));
      };
      page.onResponse(listener); watches.put(id,new Watch(page,queue,()->page.offResponse(listener)));
    }else{
      Consumer<Request> listener=r->offer(queue,request(r));
      page.onRequest(listener); watches.put(id,new Watch(page,queue,()->page.offRequest(listener)));
    }
    return id;
  }
  private static void offer(ArrayDeque<JSONObject> queue,JSONObject entry){
    if(queue.size()>=256){queue.remove();} queue.add(entry);
  }
  private void addRoute(int id,String pattern){
    Page page=currentPage.get();
    Consumer<Route> handler=route->{
      JSONObject d;
      try { d=exchange.callback(JSONObject.of("id",id,"request",request(route.request()))); }
      catch(RuntimeException e){route.abort();throw e;}
      switch(d.getString("action")){
        case "fulfill" -> {
          JSONObject h = d.getJSONObject("headers");
          Map<String,String> headers = h == null ? null : h.toJavaObject(new com.alibaba.fastjson2.TypeReference<Map<String,String>>(){});
          PlaywrightService.fulfillRoute(route, d.getIntValue("status",200), d.getString("body"), d.getString("contentType"), headers);
        }
        case "continue" -> route.resume(); case "abort" -> route.abort();
        default -> {route.abort();throw new IllegalArgumentException("Route callback did not provide a decision");}
      }
    };
    page.route(pattern,handler);routes.put(id,new Rule(page,pattern,handler));
  }
  public void close(){
    for(Watch w:watches.values()){w.remove.run();}
    for(Rule r:routes.values()){r.page.unroute(r.pattern,r.handler);}
    watches.clear();routes.clear();
  }
}
