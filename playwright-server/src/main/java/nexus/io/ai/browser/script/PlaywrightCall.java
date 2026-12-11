package nexus.io.ai.browser.script;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.*;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.assertions.PageAssertions;
import nexus.io.ai.browser.service.PlaywrightService;

/** All guest-callable names are allowlisted, including locator construction. */
public final class PlaywrightCall {
  static final List<String> FACTORIES = List.of("locator", "frameLocator", "getByRole", "getByText", "getByLabel",
      "getByPlaceholder", "getByTestId", "first", "last", "nth", "filter");
  static final Map<String, List<String>> METHODS = Map.of(
      "locator", List.of("click", "dblclick", "fill", "type", "press", "check", "uncheck", "selectOption", "hover",
          "textContent", "innerText", "inputValue", "getAttribute", "isVisible", "isEnabled", "count", "waitFor"),
      "page", List.of("goto", "reload", "goBack", "waitForURL", "waitForLoadState", "title", "url", "content", "screenshot", "evaluate"),
      "keyboard", List.of("press", "type", "insertText", "down", "up"), "mouse", List.of("click", "dblclick", "down", "up", "move", "wheel"),
      "expect", List.of("toBeVisible", "toBeHidden", "toHaveText", "toContainText", "toHaveValue", "toHaveCount", "toHaveURL", "toHaveTitle"));
  private final Page page;
  private final long task;
  public PlaywrightCall(Page page, long task) { this.page = page; this.task = task; }

  Object resolve(JSONArray chain) {
    Object node = page;
    if (chain == null || chain.size() > 64) { throw new IllegalArgumentException("Invalid locator chain"); }
    for (int i = 0; i < chain.size(); i++) {
      JSONObject link = chain.getJSONObject(i);
      String name = link.getString("name");
      if (!FACTORIES.contains(name)) { throw unsupported(name, FACTORIES); }
      Class<?> api = node instanceof Page ? Page.class : node instanceof FrameLocator ? FrameLocator.class : Locator.class;
      node = PlaywrightArguments.invoke(this, node, api, name, link.getJSONArray("args"));
    }
    return node;
  }

  public Object execute(String method, JSONObject params) {
    String[] parts = method.split("\\.", 2);
    if (parts.length != 2 || !METHODS.getOrDefault(parts[0], List.of()).contains(parts[1])) {
      throw unsupported(method, METHODS.getOrDefault(parts[0], List.of()));
    }
    String name = parts[1];
    JSONArray args = params.getJSONArray("args"), chain = params.getJSONArray("chain");
    if ("page.screenshot".equals(method)) { return screenshot(args); }
    Object node = resolve(chain);
    Object receiver = switch (parts[0]) {
      case "expect" -> node instanceof Locator loc ? assertThat(loc) : assertThat(page);
      case "keyboard" -> page.keyboard(); case "mouse" -> page.mouse(); default -> node;
    };
    Class<?> api = switch (parts[0]) {
      case "locator" -> Locator.class; case "keyboard" -> Keyboard.class; case "mouse" -> Mouse.class;
      case "expect" -> node instanceof Locator ? LocatorAssertions.class : PageAssertions.class;
      default -> Page.class;
    };
    String javaName = switch (name) {
      case "goto" -> "navigate"; case "toBeVisible" -> "isVisible"; case "toBeHidden" -> "isHidden";
      case "toContainText" -> "containsText"; default -> name.startsWith("toHave") ? "has"+name.substring(6) : name;
    };
    Object value = PlaywrightArguments.invoke(this, receiver, api, javaName, args);
    if (value instanceof Response resp) { return JSONObject.of("url",resp.url(),"status",resp.status(),"headers",resp.headers()); }
    return value;
  }

  /** Best-effort evidence; never change the target or retry the failed action. */
  public String failureScreenshot(JSONArray chain) {
    if (chain == null || chain.isEmpty()) { return null; }
    try {
      if (!(resolve(chain) instanceof Locator target) || target.count() != 1 || !target.isVisible()) { return null; }
      Path dir = Files.createDirectories(PlaywrightService.dataDir(task));
      Path output = dir.resolve("failed-" + UUID.randomUUID() + ".png");
      Files.write(output, target.screenshot(new Locator.ScreenshotOptions().setTimeout(500)), StandardOpenOption.CREATE_NEW);
      return output.toString();
    } catch (IOException | RuntimeException unavailable) { return null; }
  }

  private String screenshot(JSONArray args) {
    JSONObject opts = args.isEmpty() ? new JSONObject() : args.getJSONObject(0);
    if (!Set.of("path", "fullPage").containsAll(opts.keySet())) { throw unsupported("screenshot option", List.of("path", "fullPage")); }
    String name = opts.getString("path");
    if (name == null) { name = UUID.randomUUID()+".png"; }
    if (!name.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,120}\\.png")) { throw new IllegalArgumentException("Expected a task-local PNG filename"); }
    Path path = PlaywrightService.dataDir(task).resolve(name);
    try {
      Files.createDirectories(path.getParent());
      Files.write(path, page.screenshot(new Page.ScreenshotOptions().setFullPage(opts.getBooleanValue("fullPage"))), StandardOpenOption.CREATE_NEW);
      return path.toString();
    } catch (IOException e) { throw new IllegalArgumentException("Cannot create task screenshot", e); }
  }
  static IllegalArgumentException unsupported(String name, List<String> allowed) {
    return new IllegalArgumentException("Unsupported Playwright API: " + name + "; supported: " + allowed);
  }
}
