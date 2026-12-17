package nexus.io.ai.browser.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import org.junit.Test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

public class PlaywrightServiceTest {

  @Test
  public void expressionIsEvaluatedAsIs() {
    assertEquals("document.title", PlaywrightService.normalizeScript("  document.title  "));
    assertEquals("1 + 1", PlaywrightService.normalizeScript("1 + 1"));
    assertEquals("document.title;", PlaywrightService.normalizeScript("document.title;"));
  }

  @Test
  public void functionIsEvaluatedAsIs() {
    assertEquals("() => document.title", PlaywrightService.normalizeScript("() => document.title"));
    assertEquals("() => { return document.title; }",
        PlaywrightService.normalizeScript("() => { return document.title; }"));
    assertEquals("function () { return 1; }", PlaywrightService.normalizeScript("function () { return 1; }"));
    assertEquals("async () => await fetch('/ping')",
        PlaywrightService.normalizeScript("async () => await fetch('/ping')"));
  }

  @Test
  public void statementWithReturnIsWrapped() {
    assertEquals("() => {const a = 40; return a + 2;}",
        PlaywrightService.normalizeScript("const a = 40; return a + 2;"));
    assertEquals("() => {return 42}", PlaywrightService.normalizeScript("return 42"));
    assertEquals("() => {if (a) {return 1} return 2;}", PlaywrightService.normalizeScript("if (a) {return 1} return 2;"));
  }

  @Test
  public void returnInsideStringIsNotTreatedAsStatement() {
    assertEquals("document.querySelector('[data-return]').value",
        PlaywrightService.normalizeScript("document.querySelector('[data-return]').value"));
  }

  /**
   * 包超时用的形状归一化:三种脚本都要变成「能被 then(...) 调用的函数」
   *
   * <p>与 {@link #expressionIsEvaluatedAsIs} 那组是**两套用途**:{@code normalizeScript} 尽量保持表达式
   * 原样(Playwright 自己能求值),而包超时需要先把它变成函数,否则 {@code Promise.resolve().then(表达式)}
   * 会把非函数参数**静默忽略**掉 —— 那样脚本根本没跑,evaluate 却返回 undefined。
   */
  @Test
  public void normalizeToFunctionAlwaysProducesCallable() {
    assertEquals("() => (document.title)", PlaywrightService.normalizeToFunction(" document.title "));
    // 表达式结尾的分号要吃掉,否则 () => (expr;) 是语法错
    assertEquals("() => (document.title)", PlaywrightService.normalizeToFunction("document.title;"));
    assertEquals("() => (1 + 1)", PlaywrightService.normalizeToFunction("1 + 1"));
    // 函数式原样保留
    assertEquals("() => 1", PlaywrightService.normalizeToFunction("() => 1"));
    assertEquals("async () => await fetch('/ping')", PlaywrightService.normalizeToFunction("async () => await fetch('/ping')"));
    // 含 return 的语句片段包成函数体
    assertEquals("() => {const a = 1; return a;}", PlaywrightService.normalizeToFunction("const a = 1; return a;"));
  }

  /** Several statements without a return yield the last one's value instead of a syntax error. */
  @Test
  public void statementsWithoutReturnYieldTheLastValue() {
    assertEquals("() => {document.title='x'; return ('clicked');}",
        PlaywrightService.normalizeToFunction("document.title='x'; 'clicked'"));
    assertEquals("() => {const a=2; return (a*3);}", PlaywrightService.normalizeToFunction("const a=2; a*3;"));
    // A semicolon inside a string, template, comment or block is not a statement end.
    assertEquals("() => ('a;b')", PlaywrightService.normalizeToFunction("'a;b'"));
    assertEquals("() => (`x;${1}`)", PlaywrightService.normalizeToFunction("`x;${1}`"));
    assertEquals("() => {[1].forEach(x => { x; }); return (2);}",
        PlaywrightService.normalizeToFunction("[1].forEach(x => { x; }); 2"));
    // A declaration or control statement has no value to return.
    assertEquals("() => {const a = 1}", PlaywrightService.normalizeToFunction("const a = 1;"));
    assertEquals("() => {x(); if (a) { b() }}", PlaywrightService.normalizeToFunction("x(); if (a) { b() }"));
    // Top-level await gets an async wrapper.
    assertEquals("async () => {const r = await fetch('/'); return (r.status);}",
        PlaywrightService.normalizeToFunction("const r = await fetch('/'); r.status"));
    assertEquals(-1, PlaywrightService.lastTopLevelStatement("a; // b; c"));
  }

  /** 超时兜底:必须带上哨兵、预算,并且**不限制**时原样返回(0 = 关掉这一层) */
  @Test
  public void evalTimeoutWrapperCarriesSentinelAndBudget() {
    String wrapped = PlaywrightService.withEvalTimeout("() => 1", 60_000);
    assertTrue(wrapped.contains(PlaywrightService.EVAL_TIMEOUT_SENTINEL));
    assertTrue(wrapped.contains("60000"));
    // 用 Promise.race 赛跑,并在 finally 里清掉定时器(否则每次调用都在页面上留一个待触发 timer)
    assertTrue(wrapped.contains("Promise.race"));
    assertTrue(wrapped.contains("clearTimeout"));
    assertTrue(wrapped.contains("() => 1"));

    assertEquals("() => 1", PlaywrightService.withEvalTimeout("() => 1", 0));
    assertEquals("() => 1", PlaywrightService.withEvalTimeout("() => 1", -5));
  }

  @Test
  public void briefMessageKeepsFirstLineOfScriptError() {
    String message = "Error {\n  message='TypeError: Cannot read properties of null (reading 'click')\n"
        + "    at eval (eval at evaluate (:291:30), <anonymous>:1:32)\n  name='Error\n  stack='...\n}";
    assertEquals("TypeError: Cannot read properties of null (reading 'click')", PlaywrightService.briefMessage(message));
    assertEquals("Target page, context or browser has been closed",
        PlaywrightService.briefMessage("Target page, context or browser has been closed\nmore detail"));
    assertEquals("未知错误", PlaywrightService.briefMessage(null));
    assertEquals("未知错误", PlaywrightService.briefMessage("   "));
  }

  /**
   * 这几个标志会让 Chrome 打印「You are using an unsupported command-line flag ... Stability and
   * security will suffer.」并挂提示条,一个都不能出现在启动参数里。
   */
  @Test
  public void noUnsupportedCommandLineFlags() {
    List<String> args = PlaywrightService.chromiumArgs();
    assertFalse("不能传 --no-sandbox,Chrome 会打印不受支持的命令行标志警告", args.contains("--no-sandbox"));
    assertFalse("不能传 --disable-web-security,同样会触发那条警告", args.contains("--disable-web-security"));
    assertFalse("不能传 --disable-infobars", args.contains("--disable-infobars"));
    assertFalse("不能传 AutomationControlled 禁用参数,会触发不受支持的命令行标志提示",
        args.contains("--disable-blink-features=AutomationControlled"));
  }

  /**
   * 沙箱默认按平台来:普通桌面(Windows / macOS)开着,Linux 上关着
   *
   * <p>
   * 这条断言盯的是「别悄悄改回去」:沙箱关掉之后不只是隔离变差,窗口上还会多一条
   * {@code You are using an unsupported command-line flag: --no-sandbox} 提示条。Linux 保持关闭是因为
   * 容器里通常以 root 运行,Chrome 会直接拒绝启动。
   *
   * <p>
   * Edge 也一样开着 —— 前提是它走 CDP(端口)那条路,见下一条断言。
   */
  @Test
  public void sandboxFollowsPlatformByDefault() {
    boolean linux = PlaywrightService.isLinux();
    assertEquals("非 Linux(普通桌面)上的 Chrome 默认应当开启沙箱,Linux 默认关闭", !linux,
        PlaywrightService.chromiumSandbox(BrowserChoice.CHROME, true));
    assertEquals("内置 Chromium 与 Chrome 同一条路,默认值应当一致", !linux,
        PlaywrightService.chromiumSandbox(BrowserChoice.CHROMIUM, true));
    assertEquals("Edge 走 CDP 那条路,沙箱同样默认开着", !linux,
        PlaywrightService.chromiumSandbox(BrowserChoice.EDGE, false));
  }

  /**
   * Edge 一旦走回 Playwright 的管道启动,沙箱必须自动关掉
   *
   * <p>
   * 实测(Edge 145 / Windows):开沙箱 + 管道启动 = Edge 启动即退出。这条断言是给「以后有人把 Edge 改回
   * {@code launchPersistentContext}」准备的保险 —— 那样改的话浏览器会起不来,而这里会先把沙箱关掉。
   */
  @Test
  public void sandboxTurnsItselfOffForEdgeOverThePipe() {
    assertFalse("Edge + 管道启动不能开沙箱,否则浏览器起不来",
        PlaywrightService.chromiumSandbox(BrowserChoice.EDGE, true));
  }

  /** 两种取值都要能显式覆盖:容器里关掉、Linux 桌面上打开 */
  @Test
  public void sandboxCanBeConfiguredBothWays() {
    try {
      System.setProperty(PlaywrightService.KEY_SANDBOX, "false");
      assertFalse("browser.chromium.sandbox=false 时应当关掉沙箱",
          PlaywrightService.chromiumSandbox(BrowserChoice.CHROME, true));
      System.setProperty(PlaywrightService.KEY_SANDBOX, "true");
      assertTrue("browser.chromium.sandbox=true 时应当开启沙箱",
          PlaywrightService.chromiumSandbox(BrowserChoice.CHROME, true));
      assertTrue("Edge 走 CDP 时,显式开启同样生效",
          PlaywrightService.chromiumSandbox(BrowserChoice.EDGE, false));
      assertFalse("但 Edge 走管道时仍然要关掉(开了浏览器就起不来)",
          PlaywrightService.chromiumSandbox(BrowserChoice.EDGE, true));
      System.setProperty(PlaywrightService.KEY_SANDBOX, " true ");
      assertTrue("配置值两端有空格也要认", PlaywrightService.chromiumSandbox(BrowserChoice.CHROME, true));
    } finally {
      System.clearProperty(PlaywrightService.KEY_SANDBOX);
    }
  }

  /** Fake media flags are opt-in per launch and must never leak into a default start */
  @Test
  public void fakeMediaFlagsAreOptIn() {
    List<String> args = PlaywrightService.cdpArgs(true, BrowserChoice.CHROME);
    for (String flag : PlaywrightService.FAKE_MEDIA_ARGS) {
      assertFalse("default launch must not fake media: " + flag, args.contains(flag));
    }
    assertEquals(List.of("--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream"),
        PlaywrightService.FAKE_MEDIA_ARGS);
  }

  /** A new profile avoids the keyring for good; one that may depend on the keyring is left alone */
  @Test
  public void onlyNewProfilesUseTheBasicPasswordStore() throws Exception {
    Path fresh = Files.createTempDirectory("dsb-store").resolve("new");
    assertTrue(PlaywrightService.usesBasicPasswordStore(fresh));
    Files.createDirectories(fresh.resolve("Default"));
    Files.writeString(fresh.resolve("Local State"), "{}");
    assertTrue("later starts must keep the same store", PlaywrightService.usesBasicPasswordStore(fresh));

    Path existing = Files.createTempDirectory("dsb-store-old");
    Files.writeString(existing.resolve("Local State"), "{}");
    assertFalse(PlaywrightService.usesBasicPasswordStore(existing));
    assertFalse(Files.exists(existing.resolve(PlaywrightService.BASIC_STORE_MARKER)));
  }

  /** Managed profiles get password manager UI disabled without losing existing prefs */
  @Test
  public void seedAutomationPrefsKeepsExistingPrefs() throws Exception {
    Path profile = Files.createTempDirectory("dsb-prefs");
    Path prefs = profile.resolve("Default").resolve("Preferences");
    Files.createDirectories(prefs.getParent());
    Files.writeString(prefs, "{\"profile\":{\"name\":\"keep\"},\"intl\":{\"accept_languages\":\"zh-CN\"}}");
    PlaywrightService.seedAutomationPrefs(profile);
    JSONObject saved = JSON.parseObject(Files.readString(prefs));
    assertEquals("keep", saved.getJSONObject("profile").getString("name"));
    assertEquals("zh-CN", saved.getJSONObject("intl").getString("accept_languages"));
    assertEquals(Boolean.FALSE, saved.getBoolean("credentials_enable_service"));
    assertEquals(Boolean.FALSE, saved.getJSONObject("profile").getBoolean("password_manager_enabled"));
    assertEquals(Boolean.FALSE, saved.getJSONObject("profile").getBoolean("password_manager_leak_detection"));

    Path fresh = Files.createTempDirectory("dsb-prefs-fresh");
    PlaywrightService.seedAutomationPrefs(fresh);
    assertTrue(Files.exists(fresh.resolve("Default").resolve("Preferences")));
  }

  /** grant_permissions defaults to the page origin; non-http pages have none */
  @Test
  public void originOfKeepsSchemeHostAndExplicitPort() {
    assertEquals("http://localhost:18001", PlaywrightService.originOf("http://localhost:18001/#/chat"));
    assertEquals("https://example.com", PlaywrightService.originOf("https://example.com/a/b?q=1"));
    assertEquals("https://example.com:8443", PlaywrightService.originOf("HTTPS://example.com:8443/x"));
    assertEquals(null, PlaywrightService.originOf("about:blank"));
    assertEquals(null, PlaywrightService.originOf("data:text/html,hi"));
    assertEquals(null, PlaywrightService.originOf("file:///tmp/a.html"));
    assertEquals(null, PlaywrightService.originOf(null));
  }

  /** CDP 那条路(自己拉浏览器)不经过 Playwright,关沙箱时得自己补 --no-sandbox,开沙箱时不能补 */
  @Test
  public void cdpArgsFollowTheSandboxDecision() {
    try {
      System.setProperty(PlaywrightService.KEY_SANDBOX, "false");
      assertTrue("关沙箱时 CDP 那条路要自己加 --no-sandbox",
          PlaywrightService.cdpArgs(true, BrowserChoice.CHROME).contains("--no-sandbox"));
      System.setProperty(PlaywrightService.KEY_SANDBOX, "true");
      assertFalse("开沙箱时不能出现 --no-sandbox",
          PlaywrightService.cdpArgs(true, BrowserChoice.CHROME).contains("--no-sandbox"));
      assertFalse("Edge 走 CDP,同样不该出现 --no-sandbox",
          PlaywrightService.cdpArgs(true, BrowserChoice.EDGE).contains("--no-sandbox"));
    } finally {
      System.clearProperty(PlaywrightService.KEY_SANDBOX);
    }
  }

  /**
   * 软件 WebGL(SwiftShader)默认按平台:Linux 开,其它平台关
   *
   * <p>
   * 盯着两件事:启动参数必须同时出现在 Playwright 那条路({@link PlaywrightService#chromiumArgs})与
   * CDP 那条路({@link PlaywrightService#cdpArgs});漏掉一条,换个浏览器或换个 profile 就又回到
   * 「canvas.getContext(\"webgl\") 为 null、Turnstile 报 600010」的状态。Edge 也走 Chromium 参数。
   */
  @Test
  public void softwareWebglFollowsPlatformAndBothLaunchPaths() {
    boolean linux = PlaywrightService.isLinux();
    try {
      System.clearProperty(PlaywrightService.KEY_SOFTWARE_WEBGL);
      System.clearProperty(ChromeBrowser.KEY_EXTRA_ARGS);
      System.clearProperty(EdgeBrowser.KEY_EXTRA_ARGS);
      List<String> launch = PlaywrightService.chromiumArgs(BrowserChoice.CHROME);
      List<String> cdp = PlaywrightService.cdpArgs(true, BrowserChoice.CHROME);
      for (String flag : PlaywrightService.SOFTWARE_WEBGL_ARGS) {
        assertEquals("Linux 默认应带 " + flag + ",其他平台默认不带", linux, launch.contains(flag));
        assertEquals("CDP 启动路径也要看同一个默认值: " + flag, linux, cdp.contains(flag));
      }
      assertEquals("Edge 同样走 Chromium 参数,默认值一致", linux,
          PlaywrightService.cdpArgs(true, BrowserChoice.EDGE).containsAll(PlaywrightService.SOFTWARE_WEBGL_ARGS));
    } finally {
      System.clearProperty(PlaywrightService.KEY_SOFTWARE_WEBGL);
      System.clearProperty(ChromeBrowser.KEY_EXTRA_ARGS);
      System.clearProperty(EdgeBrowser.KEY_EXTRA_ARGS);
    }
  }

  /** 两种取值都要能显式覆盖:非 Linux 上强制打开,Linux 上关掉 */
  @Test
  public void softwareWebglCanBeConfiguredBothWays() {
    try {
      System.clearProperty(ChromeBrowser.KEY_EXTRA_ARGS);
      System.clearProperty(EdgeBrowser.KEY_EXTRA_ARGS);
      System.setProperty(PlaywrightService.KEY_SOFTWARE_WEBGL, "false");
      assertFalse("browser.chromium.softwareWebgl=false 时应关掉软件 WebGL",
          PlaywrightService.chromiumArgs(BrowserChoice.CHROME)
              .containsAll(PlaywrightService.SOFTWARE_WEBGL_ARGS));
      assertFalse("CDP 那条路同样要关掉",
          PlaywrightService.cdpArgs(false, BrowserChoice.CHROME)
              .containsAll(PlaywrightService.SOFTWARE_WEBGL_ARGS));

      System.setProperty(PlaywrightService.KEY_SOFTWARE_WEBGL, "true");
      assertTrue("显式 true 时即使不在 Linux 上也要带 SwiftShader",
          PlaywrightService.chromiumArgs(BrowserChoice.CHROME)
              .containsAll(PlaywrightService.SOFTWARE_WEBGL_ARGS));
      assertTrue("Edge 也一样",
          PlaywrightService.cdpArgs(false, BrowserChoice.EDGE)
              .containsAll(PlaywrightService.SOFTWARE_WEBGL_ARGS));
      System.setProperty(PlaywrightService.KEY_SOFTWARE_WEBGL, " true ");
      assertTrue("配置值两端有空格也要认",
          PlaywrightService.chromiumArgs(BrowserChoice.CHROME)
              .containsAll(PlaywrightService.SOFTWARE_WEBGL_ARGS));
    } finally {
      System.clearProperty(PlaywrightService.KEY_SOFTWARE_WEBGL);
      System.clearProperty(ChromeBrowser.KEY_EXTRA_ARGS);
      System.clearProperty(EdgeBrowser.KEY_EXTRA_ARGS);
    }
  }

  /** 用户在 extraArgs 里自己指定 WebGL 参数时,不再追加默认值,也不重复 */
  @Test
  public void softwareWebglDefersToUserExtraArgs() {
    try {
      System.setProperty(PlaywrightService.KEY_SOFTWARE_WEBGL, "true");
      System.setProperty(ChromeBrowser.KEY_EXTRA_ARGS, "--use-angle=gl");
      List<String> chrome = PlaywrightService.chromiumArgs(BrowserChoice.CHROME);
      assertFalse("用户指定了 --use-angle=gl,不能再塞 --use-angle=swiftshader",
          chrome.contains("--use-angle=swiftshader"));
      assertFalse("用户接管了 WebGL 配置,默认的 --enable-unsafe-swiftshader 也不加",
          chrome.contains("--enable-unsafe-swiftshader"));
      assertTrue("Edge 有自己的 extraArgs,不该被 Chrome 的配置牵连",
          PlaywrightService.chromiumArgs(BrowserChoice.EDGE)
              .containsAll(PlaywrightService.SOFTWARE_WEBGL_ARGS));

      System.setProperty(EdgeBrowser.KEY_EXTRA_ARGS, "--enable-unsafe-swiftshader");
      List<String> edge = PlaywrightService.cdpArgs(true, BrowserChoice.EDGE);
      assertEquals("用户参数由调用方追加,这里只能出现一份", 1,
          EdgeBrowser.extraArgs().stream().filter("--enable-unsafe-swiftshader"::equals).count());
      assertFalse("用户给了同一个开关,不能再补一份", edge.contains("--enable-unsafe-swiftshader"));
      assertFalse("同一个开关也意味着用户接管了 WebGL,不再补 --use-angle=swiftshader",
          edge.contains("--use-angle=swiftshader"));
    } finally {
      System.clearProperty(PlaywrightService.KEY_SOFTWARE_WEBGL);
      System.clearProperty(ChromeBrowser.KEY_EXTRA_ARGS);
      System.clearProperty(EdgeBrowser.KEY_EXTRA_ARGS);
    }
  }

  /** 两条启动路径必须共用 chromiumArgs(type):只修一条时另一条会继续没有 WebGL */
  @Test
  public void bothLaunchPathsUseTheSoftwareWebglArgs() throws Exception {
    String text = stripComments(readServiceSource());
    assertTrue("buildOptions(Playwright 持久化上下文)要按浏览器类型取参数",
        text.contains("List<String> args = chromiumArgs(type);"));
    assertTrue("cdpArgs(自拉进程 + CDP)也要按浏览器类型取参数",
        text.contains("new ArrayList<>(chromiumArgs(type))"));
  }

  /**
   * 一个任务一个实例,但不是「一个任务一个 driver」:Playwright 全进程共用一个,浏览器与 profile
   * 也是全进程共用的(见 PlaywrightService.SharedBrowser)。所以 BrowserInstance 不该再持有
   * Playwright —— 一旦持有,close 时很容易顺手把它关掉,把其它任务的浏览器一起搞死。
   */
  @Test
  public void browserInstanceDoesNotOwnPlaywright() {
    for (Field field : BrowserInstance.class.getFields()) {
      assertFalse("BrowserInstance 不应该有 playwright 字段:driver 是全进程共享的,不该由实例持有",
          "playwright".equals(field.getName()));
    }
  }

  /**
   * start 应当直接从 launchPersistentContext 开始。
   *
   * <p>直接读源码断言 {@code Playwright.create()} 只出现一次:这个调用一旦被挪回 start 里,
   * 编译和运行都不会报错,只会让每个任务白白多花几百毫秒并多一个 node 进程,靠单元测试挡住。
   */
  @Test
  public void playwrightIsCreatedOnlyOncePerProcess() throws Exception {
    String text = stripComments(readServiceSource());
    int calls = text.split("Playwright\\.create\\(\\)", -1).length - 1;
    assertEquals("Playwright.create() 应该只在共享 driver 的懒加载里出现一次,实际 " + calls + " 次", 1, calls);
  }

  /** close 只该关任务自己的页签与共用的浏览器上下文,不能关共享的 driver */
  @Test
  public void closeDoesNotShutdownSharedDriver() throws Exception {
    String text = readServiceSource();
    assertTrue("共享 driver 的收尾应该交给 shutdown hook", text.contains("addShutdownHook"));
    // close(Long) 里不能出现任何对 Playwright 实例的 close()(注释里提到不算)
    int closeMethod = text.indexOf("public RespBodyVo close(Long browserId)");
    assertTrue("找不到 close(Long) 方法,测试需要跟着改", closeMethod > 0);
    String body = stripComments(text.substring(closeMethod, text.indexOf("\n  }", closeMethod)));
    assertFalse("close(Long) 里不能关 Playwright:那是全进程共享的 driver,关掉会连累其它任务",
        body.contains("Playwright"));
  }

  /**
   * 浏览器与 profile 全进程共用,任务之间靠页签隔离
   *
   * <p>所以取页签一律走 {@code pagesOf(inst)},不能直接用 {@code inst.context.pages()} —— 后者是
   * 所有任务的页签,会让 get_tabs / switch_tab 的索引串到别的任务上。
   */
  @Test
  public void tabListingGoesThroughTaskPages() throws Exception {
    String text = stripComments(readServiceSource());
    assertFalse("不能直接用 inst.context.pages():页签要按任务过滤,用 pagesOf(inst)",
        text.contains("inst.context.pages()"));
  }

  /**
   * 启动浏览器必须走「先本机 Chrome、再内嵌 Chromium」的顺序
   *
   * <p>用 Playwright 自带的 Chromium 是这次改动要去掉的默认行为,一旦被挪回去,只有跑起来才会发现。
   */
  @Test
  public void chromeIsPreferredOverBundledChromium() throws Exception {
    String text = stripComments(readServiceSource());
    assertTrue("启动时要先问本机安装的 Google Chrome", text.contains("ChromeBrowser.executablePath()"));
    assertTrue("没有 Chrome 时才退回内嵌 Chromium", text.contains("BundledBrowser.executablePath()"));
  }

  private static String readServiceSource() throws Exception {
    Path source = Paths.get("src", "main", "java", "nexus", "io", "ai", "browser", "service", "PlaywrightService.java");
    return new String(Files.readAllBytes(source), StandardCharsets.UTF_8);
  }

  /** 去掉注释,避免 javadoc 里提到的 API 名字被当成真实调用统计进去 */
  private static String stripComments(String text) {
    StringBuilder out = new StringBuilder();
    boolean inBlock = false;
    for (String line : text.split("\n")) {
      String trimmed = line.trim();
      if (inBlock) {
        if (trimmed.contains("*/")) {
          inBlock = false;
        }
        continue;
      }
      if (trimmed.startsWith("/*")) {
        inBlock = !trimmed.contains("*/");
        continue;
      }
      int lineComment = line.indexOf("//");
      out.append(lineComment >= 0 ? line.substring(0, lineComment) : line).append('\n');
    }
    return out.toString();
  }
}
