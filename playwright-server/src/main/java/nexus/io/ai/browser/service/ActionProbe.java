package nexus.io.ai.browser.service;

import java.util.Map;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.JSHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.PlaywrightException;
import nexus.io.ai.browser.util.CredentialRedactor;

/** Read-only hit testing shared by registry and script actions. Never synthesize input. */
public final class ActionProbe {
  private ActionProbe() {}

  // Use the target document's coordinates, not a main-frame bounding box inside a child frame.
  private static final String PROBE = """
      (self, retain) => {
        if (!self?.isConnected) return null;
        const doc = self.ownerDocument, win = doc.defaultView;
        const rect = self.getBoundingClientRect();
        if (!rect.width || !rect.height || win.getComputedStyle(self).visibility !== 'visible') return null;
        const at = (x,y) => {
          let el = doc.elementFromPoint(x,y);
          while (el?.shadowRoot) {
            const inner = el.shadowRoot.elementFromPoint(x,y);
            if (!inner || inner === el) break;
            el = inner;
          }
          return el;
        };
        const hit = at(rect.x+rect.width/2,rect.y+rect.height/2);
        const contains = (parent, el) => {
          for (; el; el=el.assignedSlot || el.parentElement || el.getRootNode().host) {
            if (el === parent) return true;
          }
          return false;
        };
        if (!hit || contains(self,hit) || contains(hit,self)) return null;
        const indices = win[Symbol.for('dsb.stateIndices')];
        const describe = el => ({tag:el.tagName, role:el.getAttribute('role'),
          id:el.id || null, className:el.getAttribute('class')?.slice(0,120),
          index:indices?.get?.(el), name:el.getAttribute('aria-label')?.slice(0,60),
          text:el.matches('input,textarea,[contenteditable]') ? '' : (el.innerText || '').trim().replace(/\\s+/g,' ').slice(0,60)});
        const box = hit.getBoundingClientRect();
        const full = !self.matches(':disabled,[aria-disabled=true]') &&
          [0.1,0.9].every(dx=>[0.1,0.9].every(dy=>contains(hit,at(rect.x+dx*rect.width,rect.y+dy*rect.height))));
        const report = {full,hit:describe(hit),checked:self.checked};
        if (!retain) return report;
        const geometry = r => [r.x,r.y,r.width,r.height].join(',');
        return full ? {self,hit,geometry:geometry(rect)+'/'+geometry(box),report} : null;
      }
      """;

  /** evaluateAll does not wait for a missing target or arbitrarily choose one of several matches. */
  public static Map<?,?> hitTest(Object target) {
    try {
      Object raw = target instanceof Locator loc ? loc.evaluateAll("els => els.length === 1 && ("+PROBE+")(els[0])")
          : target instanceof ElementHandle el ? el.evaluate(PROBE) : null;
      return raw instanceof Map<?,?> map ? map : null;
    } catch (PlaywrightException unavailable) { return null; }
  }

  /** A changing, partial or transient cover is left to Playwright's normal actionability checks. */
  private static String stableBlocker(Locator locator, double budgetMs, Boolean desiredChecked) {
    if (budgetMs < 3000) { return null; }
    Map<?,?> initial = hitTest(locator);
    if (initial == null || !Boolean.TRUE.equals(initial.get("full"))) { return null; }
    if (desiredChecked!=null && !Boolean.valueOf(!desiredChecked).equals(initial.get("checked"))) { return null; }
    JSHandle baseline = null;
    try {
      baseline = locator.evaluateHandle(PROBE,true,new Locator.EvaluateHandleOptions().setTimeout(150));
      long start = System.nanoTime();
      do {
        CommandControl.checkpoint("checking-cover");
        locator.page().waitForTimeout(150);
        Object same = locator.evaluateAll("""
            (els, before) => {
              if (!before || els.length !== 1 || els[0] !== before.self) return null;
              const now = (%s)(els[0],true);
              return now && before.hit === now.hit && before.geometry === now.geometry ? now.report : null;
            }
            """.formatted(PROBE),baseline);
        if (!(same instanceof Map<?,?> sample)) { return null; }
        if (desiredChecked!=null && desiredChecked.equals(sample.get("checked"))) { return null; }
        if (System.nanoTime()-start >= 2_500_000_000L) { return blocker(sample); }
      } while (true);
    } catch (PlaywrightException unavailable) { return null; }
    finally {
      if (baseline != null) {
        try { baseline.dispose(); } catch (PlaywrightException detached) { /* Navigation released it. */ }
      }
    }
  }

  /** Spend a single budget on observation and the one native dispatch. */
  public static double pointerTimeout(Locator locator, double budgetMs) {
    return pointerTimeout(locator,budgetMs,null);
  }

  public static double pointerTimeout(Locator locator, double budgetMs, Boolean desiredChecked) {
    long start = System.nanoTime();
    String blocker = stableBlocker(locator,budgetMs,desiredChecked);
    if (blocker != null) { throw obscured(blocker); }
    CommandControl.checkpoint("action");
    return Math.max(1, budgetMs - (System.nanoTime()-start)/1_000_000);
  }

  static PlaywrightException obscured(String blocker) {
    return new PlaywrightException("[ELEMENT_OBSCURED] "+ActionError.actionReason("intercepts pointer events",blocker));
  }

  public static String blocker(Map<?,?> probe) {
    if (probe == null || !(probe.get("hit") instanceof Map<?,?> hit)) { return null; }
    String tag = String.valueOf(hit.get("tag")).toLowerCase(java.util.Locale.ROOT);
    if (!tag.matches("[a-z][a-z0-9-]{0,40}")) { tag="element"; }
    String role = hit.get("role") instanceof String r && r.matches("[a-zA-Z-]{1,30}") ? " role="+r : "";
    String index = hit.get("index") instanceof Number n ? "["+n.intValue()+"]" : "";
    String name = hit.get("name") instanceof String s ? s : (String)hit.get("text");
    if (name == null || name.isBlank() || name.matches("(?is).*(?:password|token|secret|cookie|authorization|api[-_]?key|://|@).*")) {
      name = "";
    } else {
      name = " \""+CredentialRedactor.redactBody(name).replaceAll("[\\p{Cntrl}\\p{Z}]+"," ")+"\"";
    }
    return index+"<"+tag+role+">"+name;
  }
}
