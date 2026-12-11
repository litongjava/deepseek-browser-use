package nexus.io.ai.browser.script;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.*;

/** Exact request/response handles are scoped to one invocation, never looked up by URL alone. */
public final class ScriptNetwork implements AutoCloseable {
  private record Watch(Page page,ArrayDeque<JSONObject> pending,Runnable remove) {}
  private final Supplier<Page> currentPage;
  private final BooleanSupplier startRecorder;
  private final Function<Response,String> requestId;
  private final Function<String,String> readBody;
  private final PlaywrightCall bridge;
  private final Map<Integer,Watch> watches = new HashMap<>();
  private int serial;
  public ScriptNetwork(Supplier<Page> currentPage, PlaywrightCall bridge, BooleanSupplier startRecorder,
      Function<Response,String> requestId, Function<String,String> readBody) {
    this.currentPage=currentPage; this.bridge=bridge; this.startRecorder=startRecorder;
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
      default -> throw new IllegalArgumentException("Unsupported network call: "+op);
    };
  }

  private int begin(boolean response) {
    if (!startRecorder.getAsBoolean()) { throw new IllegalStateException("Network recording disabled"); }
    Page page=currentPage.get();
    int id=++serial;
    ArrayDeque<JSONObject> queue=new ArrayDeque<>();
    if(response){
      Consumer<Response> listener=r->{
        offer(queue,JSONObject.of("id",requestId.apply(r),"ref",bridge.ref(r),"url",r.url()));
      };
      page.onResponse(listener); watches.put(id,new Watch(page,queue,()->page.offResponse(listener)));
    }else{
      Consumer<Request> listener=r->offer(queue,JSONObject.of("ref",bridge.ref(r),"url",r.url()));
      page.onRequest(listener); watches.put(id,new Watch(page,queue,()->page.offRequest(listener)));
    }
    return id;
  }
  private static void offer(ArrayDeque<JSONObject> queue,JSONObject entry){
    if(queue.size()>=256){queue.remove();} queue.add(entry);
  }
  public void close(){
    for(Watch w:watches.values()){w.remove.run();}
    watches.clear();
  }
}
