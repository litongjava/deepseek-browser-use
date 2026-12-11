package nexus.io.ai.browser.script;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Set;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.Locator;

/** Adapt JSON scalars and documented options to Playwright's typed Java overloads. */
final class PlaywrightArguments {
  private static final Set<String> OPTIONS = Set.of("timeout", "waitUntil", "exact", "name", "checked", "disabled",
      "pressed", "selected", "includeHidden", "expanded", "level", "hasText", "hasNotText", "has", "hasNot",
      "state", "force", "delay", "button", "clickCount", "steps", "noWaitAfter", "trial", "ignoreCase", "useInnerText");
  private PlaywrightArguments() {}

  static Object invoke(PlaywrightCall scope, Object receiver, Class<?> api, String name, JSONArray args) {
    if (args == null) { throw new IllegalArgumentException("Expected Playwright arguments"); }
    String failure = "Unsupported Playwright API: " + api.getSimpleName() + "." + name + " arguments";
    for (Method method : api.getMethods()) {
      if (!method.getName().equals(name) || method.getParameterCount() != args.size()) { continue; }
      Object[] values = new Object[args.size()];
      try {
        for (int i = 0; i < values.length; i++) { values[i] = convert(scope, method.getParameterTypes()[i], args.get(i)); }
      } catch (IllegalArgumentException mismatch) {
        failure = mismatch.getMessage();
        continue;
      }
      // Conversion is speculative; dispatch is not. Never try another overload after invoking the browser.
      try { return method.invoke(receiver, values); }
      catch (InvocationTargetException e) {
        Throwable cause = e.getCause();
        if (cause instanceof RuntimeException runtime) { throw runtime; }
        if (cause instanceof AssertionError assertion) { throw new IllegalArgumentException(assertion.getMessage()); }
        throw new IllegalStateException(cause);
      } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }
    throw new IllegalArgumentException(failure);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Object convert(PlaywrightCall scope, Class<?> type, Object value) {
    if (type == Object.class || (type == String.class && value instanceof String)
        || ((type == boolean.class || type == Boolean.class) && value instanceof Boolean)) { return value; }
    if ((type == double.class || type == Double.class) && value instanceof Number n) { return n.doubleValue(); }
    if ((type == int.class || type == Integer.class) && value instanceof Number n && n.doubleValue() == n.intValue()) { return n.intValue(); }
    if (type.isEnum() && value instanceof String s) { return Enum.valueOf((Class) type, s.toUpperCase(Locale.ROOT)); }
    if (type == String[].class && value instanceof JSONArray a && a.stream().allMatch(String.class::isInstance)) {
      return a.toArray(String[]::new);
    }
    if (type == Locator.class && value instanceof JSONArray chain) { return scope.resolve(chain); }
    if (type.getName().startsWith("com.microsoft.playwright.") && type.getSimpleName().endsWith("Options") && value instanceof JSONObject obj) {
      try {
        Object opts = type.getConstructor().newInstance();
        for (String key : obj.keySet()) {
          if (!OPTIONS.contains(key)) { throw new IllegalArgumentException("Unsupported Playwright API: option " + key); }
          String setter = "set" + Character.toUpperCase(key.charAt(0)) + key.substring(1);
          invoke(scope, opts, type, setter, JSONArray.of(obj.get(key)));
        }
        return opts;
      } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }
    throw new IllegalArgumentException("Unsupported Playwright argument; expected " + type.getSimpleName());
  }
}
