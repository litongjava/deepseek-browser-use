package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.*;
import com.microsoft.playwright.*;
import nexus.io.ai.browser.util.CredentialRedactor;
import java.util.*;

public final class ScriptDiagnostic {
  private static final String MASK="[redacted]";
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
    copy.replaceAll((key,value) -> {
      String text=value instanceof String s?s:JSON.toJSONString(value);
      return text.length()>240?text.substring(0,240)+"…":value;
    });
    return copy;
  }
  public static String message(String text) {
    if (text==null) { return "Script failed"; }
    for (String line:text.split("\\R")) {
      line=line.strip();
      if (line.isEmpty() || line.equals("Error {")) { continue; }
      if (line.startsWith("message='")) { line=line.substring(9); }
      return CredentialRedactor.redactBody(line.substring(0,Math.min(400,line.length())));
    }
    return "Script failed";
  }
  private ScriptDiagnostic() {}
}
