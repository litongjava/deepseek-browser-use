package nexus.io.ai.browser.script;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.regex.Pattern;
import java.lang.reflect.Array;
import java.lang.reflect.Type;
import java.lang.reflect.ParameterizedType;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import nexus.io.ai.browser.upload.UploadStore;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.options.FilePayload;
import com.microsoft.playwright.options.RequestOptions;

/** Adapt JSON scalars and documented options to Playwright's typed Java overloads. */
final class PlaywrightArguments {
  static final String STAGED_ONLY = "setInputFiles accepts staged uploads or in-memory file payloads, not paths on this computer. "
      + "Run `dsb upload FILE` in a shell first and pass the file name it prints";

  private PlaywrightArguments() {}

  static Pattern pattern(Object value) {
    if (!(value instanceof JSONObject re) || !(re.get("$regex") instanceof String source) || !(re.get("flags") instanceof String flags)) {
      throw new IllegalArgumentException("Expected a Playwright RegExp");
    }
    int bits = 0;
    for (char flag : flags.toCharArray()) {
      bits |= switch (flag) {
        case 'i' -> Pattern.CASE_INSENSITIVE; case 's' -> Pattern.DOTALL; case 'm' -> Pattern.MULTILINE;
        default -> throw new IllegalArgumentException("Playwright RegExp supports flags i, m and s");
      };
    }
    return Pattern.compile(source,bits);
  }

  static Object invoke(PlaywrightCall scope, Object receiver, Class<?> api, String name, JSONArray args) {
    return invoke(scope,receiver,api,name,args,() -> {});
  }

  static Object invoke(PlaywrightCall scope, Object receiver, Class<?> api, String name, JSONArray args, Runnable dispatch) {
    if (args == null) { throw new IllegalArgumentException("Expected Playwright arguments"); }
    String failure = "Unsupported Playwright API: " + api.getSimpleName() + "." + name + " arguments";
    for (Method method : api.getMethods()) {
      if (!method.getName().equals(name) || method.getParameterCount() != args.size()) { continue; }
      Object[] values = new Object[args.size()];
      try {
        for (int i = 0; i < values.length; i++) {
          Class<?> type=method.getParameterTypes()[i];
          if (name.equals("setInputFiles") && type==Path.class && args.get(i) instanceof String s) { values[i]=staged(s); }
          else if (name.equals("setInputFiles") && type==Path[].class && args.get(i) instanceof JSONArray a && a.stream().allMatch(String.class::isInstance)) {
            values[i]=a.stream().map(s -> staged((String)s)).toArray(Path[]::new);
          } else { values[i] = convert(scope, method.getGenericParameterTypes()[i], args.get(i)); }
        }
      } catch (IllegalArgumentException mismatch) {
        // For a file name, the staged-upload advice says more than the last overload's type.
        if (!STAGED_ONLY.equals(failure)) { failure = mismatch.getMessage(); }
        continue;
      }
      // Conversion is speculative; dispatch is not. Never try another overload after invoking the browser.
      try {
        dispatch.run();
        scope.dispatched(receiver,name);
        Object result=method.invoke(receiver, values);
        return method.getReturnType()==void.class ? Void.TYPE : result;
      }
      catch (InvocationTargetException e) {
        Throwable cause = e.getCause();
        if (cause instanceof RuntimeException runtime) { throw runtime; }
        if (cause instanceof AssertionError assertion) { throw new IllegalArgumentException(assertion.getMessage(),assertion); }
        throw new IllegalStateException(cause);
      } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }
    throw new IllegalArgumentException(failure);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Object convert(PlaywrightCall scope, Type target, Object value) {
    if (target instanceof ParameterizedType p) {
      if (p.getRawType()==List.class && value instanceof JSONArray arr) {
        return arr.stream().map(o -> convert(scope,p.getActualTypeArguments()[0],o)).toList();
      }
      if (p.getRawType()==Map.class && value instanceof JSONObject obj && obj.values().stream().allMatch(String.class::isInstance)) { return obj; }
    }
    if (!(target instanceof Class<?> type)) { throw new IllegalArgumentException("Unexpected argument for "+target.getTypeName()); }
    if (type == Pattern.class) { return pattern(value); }
    if (value instanceof JSONObject ref && ref.containsKey("$pw") && (PlaywrightSurface.APIS.contains(type) || type==Object.class)) {
      Object resolved=scope.handle(ref.getIntValue("$pw"));
      if (type.isInstance(resolved)) { return resolved; }
    }
    if (type == Object.class || (type == String.class && value instanceof String)
        || ((type == boolean.class || type == Boolean.class) && value instanceof Boolean)) { return value; }
    if ((type == double.class || type == Double.class) && value instanceof Number n) { return n.doubleValue(); }
    if ((type == int.class || type == Integer.class) && value instanceof Number n && n.doubleValue() == n.intValue()) { return n.intValue(); }
    if (type.isEnum() && value instanceof String s) { return Enum.valueOf((Class) type, s.toUpperCase(Locale.ROOT).replace('-','_')); }
    if (type==byte[].class && value instanceof String s) { return Base64.getDecoder().decode(s); }
    if (type==byte.class && value instanceof Number n && n.intValue()>=0 && n.intValue()<=255) { return n.byteValue(); }
    if (type.isArray() && value instanceof JSONArray a) {
      Object array=Array.newInstance(type.componentType(),a.size());
      for (int i=0;i<a.size();i++) { Array.set(array,i,convert(scope,type.componentType(),a.get(i))); }
      return array;
    }
    if (type==FilePayload.class && value instanceof JSONObject f) {
      return new FilePayload(f.getString("name"),f.getString("mimeType"),(byte[])convert(scope,byte[].class,f.get("buffer")));
    }
    if (type.getName().startsWith("com.microsoft.playwright.") && type.getSimpleName().endsWith("Options") && value instanceof JSONObject obj) {
      try {
        Object opts = type==RequestOptions.class?RequestOptions.create():type.getConstructor().newInstance();
        for (String key : obj.keySet()) {
          if (key.isEmpty() || key.equals("path")) { throw new IllegalArgumentException("Host paths are not script options"); }
          String setter = "set" + Character.toUpperCase(key.charAt(0)) + key.substring(1);
          invoke(scope, opts, type, setter, JSONArray.of(obj.get(key)));
        }
        return opts;
      } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }
    throw new IllegalArgumentException("Unsupported Playwright argument; expected " + type.getSimpleName());
  }

  private static Path staged(String name) {
    try {
      Path root=UploadStore.dir().toRealPath(), path=root.resolve(name).toRealPath();
      if (path.getParent().equals(root) && Files.isRegularFile(path)) { return path; }
    } catch (IOException missing) { /* Missing or not staged. */ }
    throw new IllegalArgumentException(STAGED_ONLY);
  }
}
