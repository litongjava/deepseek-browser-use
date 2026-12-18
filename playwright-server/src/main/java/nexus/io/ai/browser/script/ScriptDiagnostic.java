package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.*;
import com.microsoft.playwright.*;
import nexus.io.ai.browser.service.ActionError;
import nexus.io.ai.browser.service.ActionProbe;
import nexus.io.ai.browser.util.CredentialRedactor;
import java.util.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

public final class ScriptDiagnostic {
  private static final String MASK="[redacted]";
  private static final Pattern QUERY=Pattern.compile("([?&#])([^\\s=&#?]+)=([^&#\\s]*)");
  private static final Pattern USER_INFO=Pattern.compile("(https?://)[^/@\\s]+@",Pattern.CASE_INSENSITIVE);
  public static String scrubText(String text) {
    if (text==null) { return null; }
    String clean=USER_INFO.matcher(text).replaceAll("$1"+MASK+"@");
    Matcher pairs=QUERY.matcher(clean);
    return pairs.replaceAll(m -> {
      String key=m.group(2);
      try { key=URLDecoder.decode(key,StandardCharsets.UTF_8); } catch (IllegalArgumentException malformed) { /* Keep original key. */ }
      return Matcher.quoteReplacement(CredentialRedactor.secretKey(key)?m.group(1)+m.group(2)+"="+MASK:m.group());
    });
  }
  private static Object scrub(Object value) {
    if (value instanceof String s) { return scrubText(s); }
    if (value instanceof JSONObject o) { o.replaceAll((k,v)->scrub(v)); }
    if (value instanceof JSONArray a) { a.replaceAll(ScriptDiagnostic::scrub); }
    return value;
  }
  public static JSONObject state(Object snapshot) {
    JSONObject copy=JSONObject.parseObject(JSON.toJSONString(snapshot));
    CredentialRedactor.redactNode(copy,MASK); scrub(copy); return copy;
  }
  private static final String PASSWORD="e => { const c=e.control || e; return c.type === 'password' || !!c.getAttribute('autocomplete')?.includes('password'); }";
  public static boolean privateInput(String method,Object target,JSONArray args) {
    if (!(method.endsWith(".fill") || method.endsWith(".type") || method.endsWith(".pressSequentially"))) { return false; }
    try {
      Locator loc;
      if (target instanceof Locator l) { loc=l; }
      else if (target instanceof Page p) { loc=p.locator(args.getString(0)); }
      else if (target instanceof Frame f) { loc=f.locator(args.getString(0)); }
      else if (target instanceof ElementHandle e) { return !Boolean.FALSE.equals(e.evaluate(PASSWORD)); }
      else { return true; }
      return !Boolean.FALSE.equals(loc.evaluateAll("els => els.length !== 1 || ("+PASSWORD+")(els[0])"));
    } catch (RuntimeException unavailable) { return true; }
  }
  public static JSONObject summary(String method,JSONObject params,boolean sensitive,boolean privateValue) {
    if (sensitive || params==null || params.getBooleanValue("sensitive")) { return JSONObject.of("values",MASK); }
    JSONObject copy=JSONObject.parseObject(params.toJSONString());
    if (copy.get("args") instanceof JSONArray a && method.contains(".")) {
      copy.remove("id"); copy.remove("args");
      String name=method.substring(method.lastIndexOf('.')+1);
      boolean selector=method.startsWith("page.") || method.startsWith("frame.");
      boolean fill=name.equals("fill") || name.equals("type") || name.equals("pressSequentially");
      for (int i=0;i<a.size();i++) {
        String key="arg"+(i+1);
        if (i==0 && name.equals("goto")) { key="url"; }
        else if (i==0 && (name.equals("locator") || selector && Set.of("click","fill","waitForSelector","textContent","$").contains(name))) { key="selector"; }
        else if (fill && i==(selector?1:0)) { key="value"; }
        copy.put(key,privateValue && key.equals("value")?MASK:a.get(i));
      }
    }
    if (method.startsWith("input_") || method.contains("cookie") || method.contains("credentials")) {
      for (String key:List.of("value","text","cookies","credentials")) { if (copy.containsKey(key)) { copy.put(key,MASK); } }
    }
    CredentialRedactor.redactNode(copy,MASK);
    scrub(copy);
    copy.replaceAll((key,value) -> {
      String text=value instanceof String s?s:JSON.toJSONString(value);
      return text.length()>240?text.substring(0,240)+"…":value;
    });
    return copy;
  }
  public static String message(String text) {
    if (text==null) { return "Script failed"; }
    if (text.contains("\n")) {
      String reason=ActionError.actionReason(text,null);
      if (reason!=null) { return reason; }
    }
    for (String line:text.split("\\R")) {
      line=line.strip();
      if (line.isEmpty() || line.equals("Error {")) { continue; }
      if (line.startsWith("message='")) { line=line.substring(9); }
      line=scrubText(CredentialRedactor.redactBody(line));
      return line.substring(0,Math.min(400,line.length()));
    }
    return "Script failed";
  }

  /** A fixed word for why a page call failed. It never contains page or argument text, so sensitive scripts may return it. */
  public static String reason(RuntimeException error) {
    String text=error.getMessage()==null?"":error.getMessage();
    if (text.contains("strict mode violation")) { return "several_matches"; }
    if (text.contains("has been closed") || text.contains("context was destroyed")) { return "page_changed"; }
    if (text.contains("intercepts pointer events") || text.startsWith("[ELEMENT_OBSCURED]")) { return "covered"; }
    if (error.getCause() instanceof AssertionError) { return "expectation_not_met"; }
    if (error instanceof TimeoutError || text.contains("Timeout ")) {
      return text.contains("waiting for") && !text.contains("resolved to")?"not_found":"timeout";
    }
    return null;
  }

  public static String failure(String method, Object target, JSONArray args, RuntimeException error) {
    String text=error.getMessage();
    if (text == null) { return "Script failed"; }
    if (text.contains("strict mode violation")) { return ActionError.actionReason(text,null); }
    if (method.startsWith("expect.") && error.getCause() instanceof AssertionError) {
      // Assertion logs may echo both the expected and actual contents of a private field.
      return switch (method) {
        case "expect.toBeVisible" -> "element is not visible; waiting for visible";
        case "expect.toBeHidden" -> "element is still visible; waiting for hidden";
        default -> "assertion did not match; waiting for "+method;
      };
    }
    if (text.contains("intercepts pointer events") && !text.startsWith("[ELEMENT_OBSCURED]")) {
      if (args!=null && !args.isEmpty() && args.get(0) instanceof String selector) {
        if (target instanceof Page p) { target=p.locator(selector); }
        if (target instanceof Frame f) { target=f.locator(selector); }
      }
      return ActionError.actionReason(text,ActionProbe.blocker(ActionProbe.hitTest(target)));
    }
    return message(text);
  }
  private ScriptDiagnostic() {}
}
