package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.WaitForSelectorState;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Only poll attachment. Never repeat the requested read, an action, or an explicit wait. */
final class DocumentRead {
  private static final Set<String> METHODS=Set.of("boundingBox","innerText","innerHTML","textContent",
      "inputValue","getAttribute","isChecked","isDisabled","isEditable","isEnabled");

  static boolean supports(String name,JSONArray args) {
    int required=name.equals("getAttribute") ? 1 : 0;
    return METHODS.contains(name) && (required==0 || !args.isEmpty() && args.get(0) instanceof String)
        && (args.size()==required || args.size()==required+1 && args.get(required) instanceof JSONObject opts
            && (opts.isEmpty() || opts.size()==1 && opts.get("timeout") instanceof Number n && n.doubleValue()>=0));
  }

  static final class Changed extends IllegalStateException {
    Changed(String name) {
      super("[PAGE_CHANGED] Page or frame changed while waiting for locator."+name
          +". Inspect the current page and locate the target again; no action was replayed.");
    }
  }

  private static Frame frame(Page page,Object source) {
    if (source instanceof Frame frame) { return frame; }
    if (source instanceof FrameLocator nested) {
      List<ElementHandle> owners=nested.owner().elementHandles();
      try {
        if (owners.size()==1) {
          Frame child=owners.getFirst().contentFrame();
          if (child!=null) { return child; }
        }
      } finally { owners.forEach(ElementHandle::dispose); }
    }
    return page.mainFrame();
  }

  private static void check(Frame frame,JSHandle document,String name) {
    if (frame.isDetached()) { throw new Changed(name); }
    try {
      // Hash changes and pushState keep this handle valid, even when the URL changed.
      if (!Boolean.TRUE.equals(document.evaluate("d => d === document"))) { throw new Changed(name); }
    } catch (PlaywrightException error) {
      if (Thread.currentThread().isInterrupted()) { throw error; }
      throw new Changed(name);
    }
  }

  static Object run(PlaywrightCall scope,Locator loc,Object source,String name,JSONArray args,
      Map<Page,Double> defaults,long remainingMs) {
    Page page=loc.page();
    if (page==null) { return PlaywrightArguments.invoke(scope,loc,Locator.class,name,args); }
    int required=name.equals("getAttribute") ? 1 : 0;
    double timeout=args.size()>required && args.getJSONObject(required).containsKey("timeout")
        ? args.getJSONObject(required).getDoubleValue("timeout") : defaults.getOrDefault(page,30000d);
    long deadline=System.nanoTime()+(long)(Math.min(remainingMs,timeout==0 ? remainingMs : timeout)*1_000_000);
    Frame frame=frame(page,source);
    if (frame.isDetached()) { throw new Changed(name); }
    JSHandle document=frame.evaluateHandle("document");
    try {
      for (;;) {
        double left=Math.max(1,(deadline-System.nanoTime())/1e6);
        try {
          loc.waitFor(new Locator.WaitForOptions().setState(WaitForSelectorState.ATTACHED).setTimeout(Math.min(left,300)));
          break;
        } catch (TimeoutError pending) {
          check(frame,document,name);
          if (System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) { throw pending; }
        } catch (PlaywrightException failure) {
          if (frame.isDetached()) { throw new Changed(name); }
          throw failure;
        }
      }
      check(frame,document,name);
      JSONArray values=new JSONArray(args.subList(0,required));
      values.add(JSONObject.of("timeout",Math.max(1,Math.min(300,(deadline-System.nanoTime())/1e6))));
      Object value=PlaywrightArguments.invoke(scope,loc,Locator.class,name,values);
      check(frame,document,name);
      return value;
    } finally {
      try { document.dispose(); } catch (PlaywrightException closed) { /* Context is already gone. */ }
    }
  }
}
