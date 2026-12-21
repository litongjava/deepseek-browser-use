package nexus.io.ai.browser.script;

import com.microsoft.playwright.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.regex.Pattern;

/** Reflect public API contracts, never implementation classes, Object methods or host I/O. */
final class PlaywrightSurface {
  static final List<Class<?>> APIS = List.of(Page.class, Locator.class, Frame.class, FrameLocator.class,
      ElementHandle.class, JSHandle.class, Keyboard.class, Mouse.class, BrowserContext.class, Browser.class,
      Request.class, Response.class, Route.class, APIRequestContext.class, APIResponse.class, Dialog.class,
      Download.class, ConsoleMessage.class, Touchscreen.class, Clock.class, Worker.class);
  static final Map<String,String> ALIASES = Map.of("goto","navigate", "$","querySelector", "$$","querySelectorAll",
      "$eval","evalOnSelector", "$$eval","evalOnSelectorAll", "continue","resume");
  static final Map<String,String> PAGE_EXPECT = Map.of("toHaveURL","hasURL", "toHaveTitle","hasTitle");
  static final Map<String,String> LOCATOR_EXPECT = Map.ofEntries(
      Map.entry("toBeVisible","isVisible"), Map.entry("toBeHidden","isHidden"),
      Map.entry("toBeEnabled","isEnabled"), Map.entry("toBeDisabled","isDisabled"),
      Map.entry("toBeEditable","isEditable"), Map.entry("toBeChecked","isChecked"),
      Map.entry("toBeFocused","isFocused"), Map.entry("toBeEmpty","isEmpty"),
      Map.entry("toBeAttached","isAttached"), Map.entry("toBeInViewport","isInViewport"),
      Map.entry("toHaveText","hasText"), Map.entry("toContainText","containsText"),
      Map.entry("toHaveValue","hasValue"), Map.entry("toHaveCount","hasCount"),
      Map.entry("toHaveAttribute","hasAttribute"), Map.entry("toHaveClass","hasClass"), Map.entry("toHaveCSS","hasCSS"));
  static final Map<String,SortedSet<String>> NAMES = new TreeMap<>();
  static String group(Class<?> api) {
    if (api == BrowserContext.class) { return "context"; }
    if (api == APIRequestContext.class) { return "apiRequest"; }
    if (api == APIResponse.class) { return "apiResponse"; }
    if (api == JSHandle.class) { return "jsHandle"; }
    String s = api.getSimpleName(); return Character.toLowerCase(s.charAt(0))+s.substring(1);
  }
  static boolean scopeAllows(Class<?> api, String name) {
    if (api == Browser.class) { return Set.of("isConnected","version").contains(name); }
    if (api == BrowserContext.class) { return Set.of("pages","newPage","browser","grantPermissions","request").contains(name); }
    return !(api == APIRequestContext.class && Set.of("dispose","storageState").contains(name)) && !name.equals("unrouteAll");
  }
  static boolean signature(Method m) {
    if (Modifier.isStatic(m.getModifiers()) || !m.getDeclaringClass().getPackageName().startsWith("com.microsoft.playwright")) { return false; }
    return supported(m.getGenericReturnType()) && Arrays.stream(m.getGenericParameterTypes()).allMatch(PlaywrightSurface::supported);
  }
  private static boolean supported(Type type) {
    if (type instanceof ParameterizedType p) {
      return (p.getRawType() == List.class || p.getRawType() == Map.class) && Arrays.stream(p.getActualTypeArguments()).allMatch(PlaywrightSurface::supported);
    }
    if (!(type instanceof Class<?> c)) { return false; }
    if (c.isArray()) { return supported(c.componentType()); }
    return c.isPrimitive() || c == String.class || c == Pattern.class || c == Object.class || c.isEnum() || c == Boolean.class
        || Number.class.isAssignableFrom(c) || APIS.contains(c) || c.getSimpleName().endsWith("Options")
        || (c.getPackageName().equals("com.microsoft.playwright.options") && !c.isInterface());
  }
  static {
    for (Class<?> api : APIS) {
      SortedSet<String> names = new TreeSet<>();
      for (Method m : api.getMethods()) {
        if (signature(m) && scopeAllows(api,m.getName())) { names.add(m.getName()); }
      }
      ALIASES.forEach((js,java) -> { if (names.contains(java)) { names.add(js); } });
      if (api == Page.class) { names.addAll(List.of("on","once","off","waitForEvent","waitForRequest","waitForResponse","route","unroute")); }
      if (api == Response.class || api == APIResponse.class) { names.add("json"); }
      NAMES.put(group(api),names);
    }
    SortedSet<String> assertions = new TreeSet<>(LOCATOR_EXPECT.keySet());
    assertions.addAll(PAGE_EXPECT.keySet());
    NAMES.put("expect",assertions);
  }
  private PlaywrightSurface() {}
}
