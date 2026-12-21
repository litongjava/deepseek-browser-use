package nexus.io.ai.browser.script;

import java.util.List;
import java.util.Map;
import com.alibaba.fastjson2.JSONArray;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import nexus.io.ai.browser.service.ActionProbe;

/** One read-only snapshot after a strict failure. Do not parse Playwright's raw DOM or retry the action. */
final class StrictMatch {
  private StrictMatch() {}

  private static final String PREVIEW = """
      els => els.length < 2 ? [] : els.slice(0,5).map(el => {
        const rect=el.getBoundingClientRect(), win=el.ownerDocument.defaultView;
        const visible=!!(rect.width && rect.height && win.getComputedStyle(el).visibility==='visible');
        const privateArea='input,textarea,select,[contenteditable],script,style';
        const text=el.closest(privateArea) || el.querySelector(privateArea) ? '' :
          (el.innerText || el.textContent || '').trim().replace(/\\s+/g,' ').slice(0,28);
        return {tag:el.localName,text,visible};
      })
      """;

  static String preview(Object target, JSONArray args) {
    try {
      if (args!=null && !args.isEmpty() && args.get(0) instanceof String selector) {
        if (target instanceof Page p) { target=p.locator(selector); }
        if (target instanceof Frame f) { target=f.locator(selector); }
      }
      if (!(target instanceof Locator locator) || !(locator.evaluateAll(PREVIEW) instanceof List<?> rows)) { return ""; }
      StringBuilder result=new StringBuilder();
      for (int i=0;i<Math.min(rows.size(),5);i++) {
        if (!(rows.get(i) instanceof Map<?,?> row)) { continue; }
        String label=ActionProbe.blocker(Map.of("hit",row));
        String item="; "+(i+1)+") "+label+(Boolean.TRUE.equals(row.get("visible")) ? " [visible]" : " [hidden]");
        if (result.length()+item.length()>280) { break; }
        result.append(item);
      }
      return result.toString();
    } catch (RuntimeException unavailable) {
      // Navigation or a detached frame must not replace the original diagnostic.
      return "";
    }
  }
}
