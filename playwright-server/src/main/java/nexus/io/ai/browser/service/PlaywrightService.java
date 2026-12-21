package nexus.io.ai.browser.service;

import java.awt.Dimension;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import nexus.io.ai.browser.model.BrowserProfile;
import nexus.io.jfinal.aop.Aop;
import nexus.io.ai.browser.model.ProfileSelection;
import nexus.io.ai.browser.model.CloneProfileRequest;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;
import nexus.io.ai.browser.consts.BrowserUserAgent;
import nexus.io.ai.browser.dom.model.DOMElementNode;
import nexus.io.ai.browser.dom.model.DOMState;
import nexus.io.ai.browser.dom.model.FrameSnapshot;
import nexus.io.ai.browser.dom.service.DomService;
import nexus.io.ai.browser.dom.service.HtmlMarkdown;
import nexus.io.ai.browser.handler.CommandTraceLog;
import nexus.io.ai.browser.upload.UploadStore;
import nexus.io.ai.browser.validation.NavigationValidator;
import nexus.io.ai.browser.util.CredentialRedactor;
import nexus.io.ai.browser.util.ListenerProbe;
import nexus.io.ai.browser.util.OcrEngine;
import nexus.io.ai.browser.util.TextSearch;
import nexus.io.ai.browser.util.WindowsOcr;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.BrowserType.LaunchPersistentContextOptions;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Keyboard;
import com.microsoft.playwright.JSHandle;
import com.microsoft.playwright.FileChooser;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Mouse;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.Geolocation;
import com.microsoft.playwright.options.HttpCredentials;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.MouseButton;
import com.microsoft.playwright.options.SelectOption;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import com.microsoft.playwright.options.ViewportSize;
import com.microsoft.playwright.options.WaitUntilState;

import lombok.extern.slf4j.Slf4j;
import nexus.io.model.body.RespBodyVo;
import nexus.io.tio.utils.collect.Lists;
import nexus.io.tio.utils.environment.EnvUtils;
import nexus.io.tio.utils.snowflake.SnowflakeIdUtils;

@Slf4j
public class PlaywrightService {

  private static final ConcurrentHashMap<Long, BrowserInstance> INSTANCES = new ConcurrentHashMap<>();

  /** 本进程的启动时刻:「实例不存在」的报错要用它解释「是不是服务重启过了」 */
  static final long STARTED_AT = System.currentTimeMillis();

  /** 启动时刻的可读形式(报错信息与自省接口共用) */
  static final String STARTED_AT_TEXT = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
      .format(new java.util.Date(STARTED_AT));

  /**
   * 全进程共享的浏览器
   *
   * <p>
   * 一个 Chrome 进程 + 一个 profile(默认就是用户自己那份 Chrome profile),所有任务共用。任务不是
   * 「一套独立的浏览器」,而是共用浏览器上的一组页签。
   *
   * <p>
   * 为什么不能一个任务一份 profile 了:用户数据目录天生是单例 —— 同一个 User Data 目录同时只允许
   * 一个 Chrome 进程,第二个进程会把命令行交给已有实例然后自己退出,Playwright 只会看到「进程退了」。
   * 所以「用用户自己的 profile」与「一个任务一个浏览器」二选一,这里选了前者。
   */
  private static volatile SharedBrowser sharedBrowser;

  /**
   * Browsers beside {@link #sharedBrowser} that differ only in how they are shown, keyed by
   * {@link #browserKey}: a headed window on an X display while a headless browser serves other
   * tasks, or the reverse. Headless mode and the display are fixed at launch, so such a request
   * used to be refused and needed a second service port. Each one has its own profile directory,
   * because two browser processes cannot share one.
   */
  static final Map<String, SharedBrowser> SIDE_BROWSERS = new ConcurrentHashMap<>();

  /**
   * 「正在启动共享浏览器」的现场,启动结束(成功或失败)后清空
   *
   * <p>
   * 为什么需要它:{@code start} 在浏览器起来之前不会返回,而<b>首次使用(或 Playwright 升级后)驱动
   * 会先下载/升级它管理的浏览器</b> —— 这一步不受 {@code browser.launch.timeoutMs} 约束,实测能卡十几
   * 分钟。调用方(人或者 agent)在 {@code start} 超时后只能看到 {@code list_tasks} 的 {@code count=0},
   * 分不清「正在起浏览器」和「什么都没发生」,于是去查端口、查进程、重复 {@code start}。这个字段就是
   * 让 {@code list_tasks} 能回答那个问题。
   */
  private static volatile Kv launchState;

  /**
   * 全进程共享的 Playwright(driver)
   *
   * <p>
   * 只在 {@link #playwright()} 与 {@link #discardPlaywright()} 里读写,都用类锁保护。
   */
  private static volatile Playwright sharedPlaywright;

  static {
    // driver 是一个 node 子进程,服务被 Ctrl+C / kill 时要把一起收掉,别留下孤儿进程
    // 用用户 profile 时我们自己拉的那个 Chrome 同理,不然会一直占着人家的 profile
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      SharedBrowser browser = sharedBrowser;
      if (browser != null) {
        ChromeLauncher.stop(browser.process);
      }
      for (SharedBrowser side : SIDE_BROWSERS.values()) {
        ChromeLauncher.stop(side.process);
      }
      Playwright current = sharedPlaywright;
      if (current != null) {
        try {
          current.close();
        } catch (RuntimeException ignored) {
          // 正在退出,关不掉也无所谓
        }
      }
    }, "playwright-driver-shutdown"));
  }

  /** 以函数形式提交的脚本:function、async function、箭头函数 */
  private static final Pattern FUNCTION_LIKE = Pattern
      .compile("^(async\\s+)?(function\\b|\\(|[A-Za-z_$][\\w$]*\\s*=>)");

  /** 语句中的 return,用于识别需要包装成函数体的脚本片段 */
  private static final Pattern RETURN_STATEMENT = Pattern.compile("(^|[;{}\\n])\\s*return[\\s;(]");

  /** 还没有页面快照时回退使用的 CSS 选择器索引空间 */
  private static final String CLICKABLE_SELECTOR = "a, button, input[type=button], input[type=submit]";
  private static final String INPUT_SELECTOR = "input, textarea";
  private static final String FILE_SELECTOR = "input[type=file]";
  private static final String SELECT_SELECTOR = "select";

  /** 按索引操作元素时的等待上限(毫秒):元素已失效时尽快失败,不要挂满 30 秒 */
  private static final double INDEX_ACTION_TIMEOUT_MS = 5_000;

  /** get_browser_state 内联元素清单的默认上限(条):够覆盖绝大多数页面,又不至于把回执撑爆 */
  private static final int DEFAULT_MAX_INLINE_ELEMENTS = 200;

  /** 自动截图开关:关掉后动作照常执行,只是不再每次落图 */
  public static final String KEY_CAPTURE_ENABLED = "browser.capture.enabled";

  /**
   * 自动截图的单次超时(毫秒)
   *
   * <p>
   * Playwright 默认 30 秒。实测 B 站投稿页**一张都截不出来**,于是每条命令都要白等 30 秒
   * （一次会话几十条命令 = 十几分钟纯等待),而这一等换不来任何画面。这里默认收到 8 秒:
   * 正常情况下截图是几十毫秒的事,8 秒还没出来就说明这个页面截不动,早点放弃。
   */
  public static final String KEY_CAPTURE_TIMEOUT = "browser.capture.timeoutMs";

  /** 自动截图连续失败几次就熔断({@code browser.capture.failThreshold},默认 3) */
  public static final String KEY_CAPTURE_FAIL_THRESHOLD = "browser.capture.failThreshold";

  /** 熔断持续多久(毫秒,{@code browser.capture.cooldownMs},默认 120000) */
  public static final String KEY_CAPTURE_COOLDOWN = "browser.capture.cooldownMs";

  /** 自动截图单次超时默认值(毫秒) */
  private static final double DEFAULT_CAPTURE_TIMEOUT_MS = 8_000;

  /** 连续失败多少次熔断 */
  private static final int DEFAULT_CAPTURE_FAIL_THRESHOLD = 3;

  /** 熔断时长默认值(毫秒) */
  private static final long DEFAULT_CAPTURE_COOLDOWN_MS = 120_000;

  /** 动作类命令的超时(毫秒),可用配置项覆盖 */
  public static final String KEY_ACTION_TIMEOUT = "browser.action.timeoutMs";

  /** 原生点击超时后是否自动改用 JS 派发事件,默认开 */
  public static final String KEY_JS_FALLBACK = "browser.action.jsFallback";

  /**
   * 原生点击失败后是否自动改用「真实鼠标点击」(取元素盒子中心派发浏览器真实事件),默认开
   *
   * <p>
   * 它排在 JS 派发**之前**:实测 ant-design 的 {@code Modal.confirm} 确定按钮、对话框右上角 ×
   * 对 JS 派发完全无响应(点了没反应、弹窗不关,反复点还会把确认框一层层叠起来),只有真实鼠标事件才认。
   */
  public static final String KEY_MOUSE_FALLBACK = "browser.action.mouseFallback";

  /** execute_js 的脚本目录(bodyFile 只允许读这个目录下的文件) */
  public static final String KEY_JS_DIR = "browser.js.dir";

  /**
   * {@code execute_js} 的单次时间预算(毫秒,默认 60000;0 = 不限制)
   *
   * <p>
   * <b>为什么必须有这个</b>:实测(2026-10-05,在真服务上)发现 {@code page.evaluate} 连 Playwright
   * 名义上的 30 秒默认超时都**不生效** —— 40 秒后才 resolve 的 Promise 正常返回;永不 resolve 的
   * Promise 挂过 120 秒仍无响应。也就是说这条命令原本完全没有上限,调用方只能靠 HTTP 超时放弃,
   * 而放弃**不会**取消服务端已经在跑的脚本。
   *
   * <p>
   * 现在服务端在页内包一层 {@code Promise.race} 兜底(见 {@link #withEvalTimeout}),即使脚本里的
   * Promise 永不 settle,evaluate 也一定会结束。默认值给到 60 秒:足够跑「等一个慢接口」这类正常长脚本,
   * 又不至于让一次调用把会话拖死。确实需要更久时调大,或者用 {@code 0} 彻底关掉。
   */
  public static final String KEY_EVAL_TIMEOUT = "browser.eval.timeoutMs";

  /** execute_js 单次预算默认值(毫秒) */
  private static final double DEFAULT_EVAL_TIMEOUT_MS = 60_000;

  /**
   * 命令级兜底超时(毫秒,默认 90000;0 = 关闭)
   *
   * <p>
   * 它是**最后一道闸**:页内定时器只在页面 JS 还能跑时有效,渲染进程卡死或 CDP 半死时
   * 连 {@link #KEY_EVAL_TIMEOUT} 都救不了(定时器本身也跑不了)。这一层由服务端在工作线程上
   * {@code join(timeout)} 得到结论 —— 与其让调用方无限等,不如明确回一句「本次结果未知」。
   *
   * <p>
   * 默认比 {@code browser.eval.timeoutMs}(60s)大,是为了让更精确的内层超时先收口,
   * 这一层只在真的卡住时才说话。
   */
  public static final String KEY_COMMAND_TIMEOUT = "browser.command.timeoutMs";

  /** 命令级兜底默认值(毫秒) */
  private static final double DEFAULT_COMMAND_TIMEOUT_MS = 90_000;

  /**
   * 「本来就设计成要等」的命令的绝对上限(毫秒,默认 15 分钟;0 = 不限制)
   *
   * <p>
   * 这些命令的时间由它们**自己的参数**决定({@code wait_for_idle} 的 {@code timeoutSeconds=300}、
   * OCR 的 {@code browser.ocr.timeoutMs=120000}、批次最多 200 步……),用 90 秒的默认兜底一刀切会把
   * 本来正常的调用判死。但它们同样不该**永远**不回来,所以另给一个宽松的天花板。
   */
  public static final String KEY_COMMAND_HARD_TIMEOUT = "browser.command.hardTimeoutMs";

  /** 「要等」的命令的默认天花板(毫秒) */
  private static final double DEFAULT_COMMAND_HARD_TIMEOUT_MS = 900_000;

  /**
   * 允许同时有多少条「已经判定超时、但底层调用还在跑」的命令(默认 24)
   *
   * <p>
   * 超时的命令**没法真的被取消**(Playwright 的调用可能不响应中断),所以那条线程会一直留到
   * 底层返回为止。给个上限:超过就直接回 BUSY,而不是让卡死的会话把线程吃光。
   */
  public static final String KEY_COMMAND_MAX_STUCK = "browser.command.maxStuck";

  /** 同时允许的「卡住命令」默认条数 */
  private static final int DEFAULT_COMMAND_MAX_STUCK = 24;

  /**
   * 网络事件记录模式({@code browser.network.record}):{@code on}(默认) / {@code lazy} / {@code off}
   *
   * <p>
   * <b>为什么默认仍是 on</b>:请求/响应监听器确实是实测里最贵的一类噪声源(见下),但它们同时也是
   * {@code get_requests} / {@code get_response_body} / {@code wait_for_response} 的数据来源,
   * 而这三个命令都是**回看**语义 —— 挂晚了就等于「什么都没有」。实测把默认改成 lazy 之后,
   * 两条既有用例立刻挂了:{@code BrowserFrictionUpgradeTest.responseBodySurvivesNavigation}
   * (「这条 XHR 应当被记下来」)与
   * {@code BrowserResponseIntegrationTest.concurrentSameUrlResponsesKeepTheirIdsBodiesAndCallbackThread}
   * (等 12 条并发响应进入 recentResponses)。它们钉住的正是「任务一开始就在记」这个产品语义:
   * 导航 → 页面自己发 XHR → 再读,是最常见的用法,挂晚了这一整套就废了。
   *
   * <p>
   * 所以这里给的是**能不能关、能不能延后**的开关,而不是替所有人改变语义:
   *
   * <ul>
   * <li>{@code off}:永不挂。踩到 {@code response@/request@} 噪声风暴、又不需要网络数据时用它,
   * 这是唯一能**彻底**消掉那一族伪故障的设置(不订阅就不会有那个分发面)。</li>
   * <li>{@code lazy}:第一次要读网络数据时才挂。适合「只在明确要查接口时才需要流量」的用法;
   * 代价是**挂上之前发生的请求不会出现**(回执里的 {@code recordedSince} 会说明从什么时候开始记)。</li>
   * <li>{@code on}(默认):认领页签就挂,行为与历史一致。</li>
   * </ul>
   *
   * <p>
   * 每个任务都可以用 {@code start} 的 {@code networkRecording} 覆盖(见
   * {@link #start(Long, boolean, String, Boolean)}),所以「这次只是改个配置页、不需要看流量」
   * 可以按任务关掉,不必改全局配置。
   */
  public static final String KEY_NETWORK_RECORD = "browser.network.record";

  /**
   * 网络记录模式默认值:{@code on}
   *
   * <p>理由见 {@link #KEY_NETWORK_RECORD}:监听器是噪声源,但也是 {@code get_requests} 一族的数据来源,
   * 而后者是回看语义 —— 默认关掉会把功能一起关掉。噪声由「可关 + 可延后 + 伪故障按命令分级重试」处理。
   */
  private static final String DEFAULT_NETWORK_RECORD = "on";

  /** JS 设值模式返回给调用方的提醒:它只改 DOM,不保证进入框架(React/Vue)的模型 */
  private static final String JS_MODE_NOTE = "js 模式只改了 DOM 的值并派发了 input/change 事件,"
      + "不保证进入框架(React/Vue)的模型:提交或预览时可能仍然是空的。"
      + "能看见的元素请用 mode=native(默认的 auto 也会优先用真实输入)";


  /** 等待类接口的默认超时(毫秒) */
  private static final double DEFAULT_WAIT_TIMEOUT_MS = 30_000;

  /** 启动浏览器的超时(毫秒),可用配置项覆盖;Playwright 自己默认 180 秒,这里收到 60 秒以便尽快报错 */
  public static final String KEY_LAUNCH_TIMEOUT = "browser.launch.timeoutMs";

  /** 启动超时默认值(毫秒):正常启动只要几秒,60 秒足够覆盖冷启动与杀毒软件扫描 */
  private static final double DEFAULT_LAUNCH_TIMEOUT_MS = 60_000;

  /** Marks a managed profile whose cookies were never encrypted with a desktop keyring key */
  static final String BASIC_STORE_MARKER = "dsb-basic-password-store";

  /**
   * 是否开启 Chromium 沙箱
   *
   * <p>
   * 不配时按平台与浏览器默认(非 Linux 且不是 Edge 时开,其余关),见 {@link #chromiumSandbox(BrowserChoice)}。
   */
  public static final String KEY_SANDBOX = "browser.chromium.sandbox";

  /**
   * Whether Chromium-family launches get a software WebGL adapter (SwiftShader).
   *
   * <p>
   * Defaults to {@code true} on Linux, {@code false} elsewhere. A headed Chrome on Linux without
   * GPU access (containers, Xvfb/VNC) has no WebGL adapter: {@code canvas.getContext("webgl")}
   * returns {@code null}, and Cloudflare Turnstile fails with error 600010 plus
   * {@code No available adapters}, leaving its login button disabled. SwiftShader is a CPU
   * renderer, so those pages get a working WebGL context without a GPU.
   *
   * <p>
   * Explicit {@code true} / {@code false} overrides the platform default. When
   * {@code browser.chrome.extraArgs} or {@code browser.edge.extraArgs} already contains
   * {@code --use-angle}, {@code --use-gl} or {@code --enable-unsafe-swiftshader}, the user's
   * choice wins and no defaults are added.
   */
  public static final String KEY_SOFTWARE_WEBGL = "browser.chromium.softwareWebgl";

  /** Chromium flags that give a machine without GPU access a software WebGL adapter. */
  static final List<String> SOFTWARE_WEBGL_ARGS = List.of("--use-angle=swiftshader",
      "--enable-unsafe-swiftshader");

  /** 用用户 profile 时,等 Chrome 把调试端口打出来的上限(毫秒) */
  private static final long CDP_LAUNCH_TIMEOUT_MS = 60_000;

  /** 用用户 profile 时,connectOverCDP 的连接超时(毫秒) */
  private static final double CDP_CONNECT_TIMEOUT_MS = 30_000;

  /** 记录请求体/返回体时的截断长度(字符),避免把大响应塞进内存和日志 */
  private static final int MAX_RECORDED_BODY_CHARS = 4_000;

  /** wait_for_response / get_response_body 返回响应体时的默认截断长度 */
  private static final int DEFAULT_RESPONSE_BODY_CHARS = 20_000;

  /** 人机协同请求的默认等待时长(秒) */
  private static final int DEFAULT_HUMAN_TIMEOUT_SECONDS = 300;

  /** diff_dom_text 单侧最多返回的行数 */
  /** diff_dom_text 每侧最多回多少行(默认 200),可配 browser.diff.maxLines */
  private static int maxDiffLines() {
    Double configured = positiveDouble(ChromeBrowser.config("browser.diff.maxLines"), 0);
    return configured <= 0 ? DEFAULT_MAX_DIFF_LINES : configured.intValue();
  }

  private static final int DEFAULT_MAX_DIFF_LINES = 200;

  /** wait_for_response 默认先回看多少秒内已经收到过的响应 */
  private static final int DEFAULT_RESPONSE_LOOKBACK_SECONDS = 10;

  /** 截图与可交互结构化文本的落盘根目录(相对进程工作目录,由 /data/** 静态路由对外提供) */
  public static final String DATA_DIR = "data";

  /** 每次截图前最多等页面进入 DOMCONTENTLOADED 多久(毫秒),等不到也照常截图 */
  private static final double CAPTURE_SETTLE_TIMEOUT_MS = 1_500;

  /**
   * 探针发现正文被清空后,最多再等多久让 SPA 把正文重建回来(纳秒)
   *
   * <p>实测 B 站投稿页整页重建大约 1~2 秒;2.5 秒足够,又不至于让「页面真的白屏了」这种结论
   * 迟迟给不出来。
   */
  private static final long BLANK_RECOVERY_NANOS = 2_500_000_000L;

  private static final String ATTACH_HINT = "Use page and context in a new script after attaching.";

  public RespBodyVo attach(Long id, String endpoint, String targetId, String url, boolean listOnly) {
    return attach(id, endpoint, targetId, url, listOnly, false);
  }

  Browser connectExternal(String endpoint) {
    return playwright().chromium().connectOverCDP(endpoint, new BrowserType.ConnectOverCDPOptions().setTimeout(10000));
  }

  public RespBodyVo attach(Long id, String endpoint, String targetId, String url, boolean listOnly, boolean replace) {
    long taskId = id == null ? SnowflakeIdUtils.id() : id;
    BrowserInstance previous = INSTANCES.get(taskId);
    if (!listOnly && previous != null && (!replace || previous.externalBrowser == null)) {
      String hint = previous.externalBrowser == null
          ? "A managed browser cannot be replaced; explicitly close this task before calling attach. "
          : "Use browserUse.attach({endpoint, replace:true}) or browserUse.close({}) followed by browserUse.attach({endpoint}). ";
      return notStartedFailure(ActionError.TASK_ALREADY_EXISTS, "Task already exists. " + hint + ATTACH_HINT, Kv.create());
    }
    if (listOnly) {
      List<Kv> httpTargets = PlaywrightDriverCompat.listTargetsOverHttp(endpoint, 5000);
      if (httpTargets != null) {
        return RespBodyVo.ok(Kv.by("targets", httpTargets).set("mode", "external-cdp"));
      }
    }
    // Reuse the shared driver; closing a connectOverCDP Browser only drops this connection and leaves the
    // external host and its pages running.
    Browser browser = null;
    BrowserInstance instance = null;
    boolean retained = false;
    try {
      browser = connectExternal(endpoint);
      List<Kv> targets = new ArrayList<>();
      List<Page> matches = new ArrayList<>();
      List<String> ids = new ArrayList<>();
      for (BrowserContext context : browser.contexts()) {
        for (Page page : context.pages()) {
          CDPSession session = context.newCDPSession(page);
          JSONObject info;
          try {
            info = JSON.parseObject(session.send("Target.getTargetInfo").toString()).getJSONObject("targetInfo");
          } finally {
            session.detach();
          }
          String actualId = info.getString("targetId");
          targets.add(Kv.by("targetId", actualId).set("url", page.url()).set("type", info.getString("type"))
              .set("title", info.getString("title")));
          if ((targetId == null || targetId.equals(actualId)) && (url == null || url.equals(page.url()))) {
            matches.add(page);
            ids.add(actualId);
          }
        }
      }
      if (listOnly) {
        return RespBodyVo.ok(Kv.by("targets", targets).set("mode", "external-cdp"));
      }
      if (matches.size() != 1) {
        return targetSelectionFailure(targets, matches.size());
      }
      Page page = matches.get(0);
      instance = new BrowserInstance(taskId, page.context(), page, Path.of("."), null);
      instance.externalBrowser = browser;
      instance.externalIdentity = Kv.by("mode", "external-cdp").set("lifecycleOwner", "external")
          .set("targetId", ids.get(0)).set("url", page.url()).set("targetType", "page")
          .set("host", "unknown").set("product", browser.version()).set("environment", "unknown")
          .set("attachment", Kv.by("targetId", ids.get(0)).set("attachedUrl", page.url())
              .set("attachedAt", java.time.Instant.now().toString()));
      instance.pages.add(page);
      instance.recorderMode = "off";
      attachListeners(instance, page);
      Kv identity = externalObservation(instance);
      Kv result = Kv.by("id", taskId).set("browser", identity).set("replaced", previous != null).set("hint", ATTACH_HINT);
      // Coordinate only publication with start/close. Never overwrite a task changed during CDP I/O.
      synchronized (PlaywrightService.class) {
        CommandControl.checkpoint("attach-publication");
        if (!browser.isConnected() || page.isClosed() || !Boolean.TRUE.equals(((Kv) identity.get("page")).get("available"))) {
          return notStartedFailure("EXTERNAL_TARGET_CLOSED", "New target unavailable; run targets and attach again", Kv.create());
        }
        retained = previous == null ? INSTANCES.putIfAbsent(taskId, instance) == null
            : INSTANCES.replace(taskId, previous, instance);
        if (!retained) {
          return notStartedFailure("TASK_CHANGED", "Task changed during attach; check the current binding before retrying", Kv.create());
        }
      }
      if (previous != null) {
        disconnectExternal(previous, previous.externalBrowser);
      }
      return RespBodyVo.ok(result);
    } catch (CancellationException cancelled) {
      throw cancelled;
    } catch (RuntimeException error) {
      return notStartedFailure("EXTERNAL_ATTACH_FAILED", "External CDP attach failed; enable the debugging port and verify endpoint: "
          + briefMessage(error.getMessage()), Kv.create());
    } finally {
      if (!retained && browser != null) {
        disconnectExternal(instance, browser);
      }
    }
  }

  // A stale connection may already be dead. Cleanup must not mask a refusal or undo a committed swap.
  private static void disconnectExternal(BrowserInstance instance, Browser browser) {
    if (instance != null) {
      instance.detached = true;
      for (Page page : new ArrayList<>(instance.pages)) {
        try {
          detachTaskPage(instance, page);
        } catch (RuntimeException error) {
          log.warn("Failed to detach external task {}: {}", instance.id, error.getMessage());
        }
      }
      instance.pages.clear();
    }
    try {
      browser.close();
    } catch (RuntimeException error) {
      log.warn("External CDP disconnect failed: {}", error.getMessage());
    }
  }

  /**
   * Builds the refusal for an attach selection that matched zero or several pages.
   *
   * <p>Nothing was attached, so the result is marked not-started and the caller may retry after
   * fixing the selector.
   */
  static RespBodyVo targetSelectionFailure(List<Kv> targets, int matched) {
    String code = matched == 0 ? "EXTERNAL_TARGET_NOT_FOUND" : "EXTERNAL_TARGET_AMBIGUOUS";
    String reason = matched == 0 ? "No target matched" : matched + " targets matched";
    return notStartedFailure(code, reason + "; run targets and select by targetId or exact URL",
        Kv.by("targets", targets).set("matched", matched));
  }

  /**
   * Builds a coded failure for a command that was refused before any side effect.
   *
   * <p>ActionService reads actionStatus "not-started" and reports the command as not dispatched
   * (retrySafe true), matching the precondition-failure path.
   */
  static RespBodyVo notStartedFailure(String code, String message, Kv data) {
    RespBodyVo failure = RespBodyVo.fail("[" + code + "] " + message);
    failure.setData(data.set("errorCode", code).set("actionExecuted", false).set("actionStatus", "not-started"));
    return failure;
  }

  public long start(Long id, boolean headless) {
    return start(id, headless, null);
  }

  /**
   * 启动一个任务的浏览器,并指定用哪个浏览器
   *
   * <p>
   * 浏览器与 profile 是全进程共用的(见 {@link SharedBrowser}):所有任务用同一个浏览器进程、同一份
   * profile,任务之间靠**页签**隔离。所以这里的 {@code browser} 决定的是「这台服务当前用哪个浏览器」,
   * 而不是「这个任务单独起一个浏览器」。
   *
   * <p>
   * {@code browser} 的取值见 {@link BrowserChoice}:{@code auto}(不传时的默认,行为与以前完全一致:本机
   * Google Chrome 优先,没装退回内置 Chromium)、{@code chromium}(只内置那一份,不碰本机 Chrome)、
   * {@code chrome}(只本机 Google Chrome,没装直接失败)、{@code edge}(只本机 Microsoft Edge,没装直接
   * 失败)、{@code firefox}(Playwright 自带的那份)。
   *
   * <p>
   * 换浏览器等于换一个进程(profile 也跟着换):正在跑的任务与这个类型不一致时,这里会明确报错而不是
   * 悄悄换掉别人的浏览器 —— 先 {@code close} 掉在跑的任务再换。
   *
   * @param id       任务 ID,传 null 时自动生成雪花 ID
   * @param headless 是否无头
   * @param browser  浏览器类型;null 或空串表示用配置里的默认值({@code browser.type} / 老的
   *                 {@code browser.engine})
   * @return 该任务使用的 ID
   * @throws IllegalArgumentException 传了不认识的值
   */
  public long start(Long id, boolean headless, String browser) {
    return start(id, headless, browser, null);
  }

  /**
   * 同上,外加按任务指定网络记录模式({@code networkRecording})
   *
   * <p>
   * 传 {@code true} = 从认领页签起就记录请求/响应(老行为);{@code false} = 这个任务永不记录;
   * 不传 = 按全局配置 {@code browser.network.record}(默认 {@code lazy},第一次要读网络数据时才挂)。
   *
   * <p>
   * 之所以做成**每个任务**都能指定:记录网络会让这个任务背上四个上下文级监听器,而它们的异常
   * (对象已释放)会砸在**后续任意一次 API 调用**上。多数任务从不读网络数据,只有排查接口的任务才需要 ——
   * 让最清楚这一次要不要看流量的调用方决定,比全局一刀切合适。
   */
  public long start(Long id, boolean headless, String browser, Boolean networkRecording) {
    return start(id, headless, browser, networkRecording, null);
  }

  public RespBodyVo listProfiles() {
    return RespBodyVo.ok(Kv.by("profiles", Aop.get(BrowserProfileService.class).listProfiles().stream().map(BrowserProfile::toKv).toList()));
  }

  public RespBodyVo deleteProfile(String name) {
    synchronized (PlaywrightService.class) {
      Path deleted = Aop.get(BrowserProfileService.class).deleteProfile(name);
      return RespBodyVo.ok(Kv.by("name", name).set("deleted", deleted.toString()));
    }
  }

  public RespBodyVo cloneProfile(CloneProfileRequest input) {
    synchronized (PlaywrightService.class) {
      return RespBodyVo.ok(Aop.get(BrowserProfileService.class).cloneProfile(input).toKv());
    }
  }

  public long start(Long id, boolean headless, String browser, Boolean networkRecording, ProfileSelection selection) {
    return start(id, headless, browser, networkRecording, selection, null);
  }

  /**
   * Same as above, plus fake media capture.
   *
   * @param fakeMedia true = launch Chromium with {@link #FAKE_MEDIA_ARGS}; false = require a browser
   *                  without them; null = reuse whatever the shared browser already has
   */
  public long start(Long id, boolean headless, String browser, Boolean networkRecording, ProfileSelection selection,
      Boolean fakeMedia) {
    return start(id, headless, browser, networkRecording, selection, fakeMedia, null, false);
  }

  /**
   * Same as above.
   *
   * @param display   X display for the browser window (for example {@code :1} for a VNC session); fixed at launch
   * @param ephemeral use a throwaway profile deleted when the browser closes, so no login survives the task
   */
  public long start(Long id, boolean headless, String browser, Boolean networkRecording, ProfileSelection selection,
      Boolean fakeMedia, String display, boolean ephemeral) {
    return start(id, headless, browser, networkRecording, selection, fakeMedia, display, ephemeral, null);
  }

  /** Omitted accessibility is best effort on new local X11 Chrome processes; true requires registration. */
  public long start(Long id, boolean headless, String browser, Boolean networkRecording, ProfileSelection selection,
      Boolean fakeMedia, String display, boolean ephemeral, Boolean accessibility) {
    if (Boolean.TRUE.equals(accessibility)) {
      BrowserChoice choice = browser == null || browser.isBlank() ? BrowserChoice.AUTO : BrowserChoice.parse(browser);
      if (!isLinux() || headless || (choice != BrowserChoice.AUTO && choice != BrowserChoice.CHROME)
          || !LinuxAccessibility.localDisplay(display)) {
        throw new IllegalArgumentException("accessibility requires headed Linux Chrome with a local X11 display (e.g. :1)");
      }
      browser = "chrome";
    }
    pendingAccessibility.set(accessibility);
    try {
      return startConfigured(id, headless, browser, networkRecording, selection, fakeMedia, display, ephemeral);
    } finally {
      pendingAccessibility.remove();
    }
  }

  private long startConfigured(Long id, boolean headless, String browser, Boolean networkRecording, ProfileSelection selection,
      Boolean fakeMedia, String display, boolean ephemeral) {
    synchronized (PlaywrightService.class) {
      if (display != null && !display.isBlank() && !display.matches("[A-Za-z0-9._-]*:\\d+(\\.\\d+)?")) {
        throw new IllegalArgumentException("display must look like :1 or host:0.0; received: " + display);
      }
      if (ephemeral && selection != null && selection.explicit()) {
        throw new IllegalArgumentException("ephemeral creates its own profile; do not combine it with profile or userDataDir");
      }
      if (ephemeral && browser != null && !browser.isBlank()) {
        BrowserChoice wanted = BrowserChoice.parse(browser);
        if (wanted != BrowserChoice.AUTO && wanted != BrowserChoice.CHROME) {
          throw new IllegalArgumentException("ephemeral requires browser=chrome (or auto)");
        }
      }
      // Playwright may not dispatch the disconnect until its next API call. A stale task ID
      // would otherwise block start before Chrome gets a chance to reclaim the profile.
      if (isLinux()) {
        forgetExitedChrome(sharedBrowser);
        SIDE_BROWSERS.values().forEach(PlaywrightService::forgetExitedChrome);
      }
      if (ephemeral) {
        BrowserProfile temporary = ephemeralProfile(headless);
        return startSelected(id, headless, "chrome", networkRecording, temporary, fakeMedia, display);
      }
      BrowserProfile profile = Aop.get(BrowserProfileService.class).resolve(selection);
      if (profile != null) {
        BrowserChoice choice = browser == null || browser.isBlank() ? BrowserChoice.AUTO : BrowserChoice.parse(browser);
        if (choice != BrowserChoice.AUTO && choice != BrowserChoice.CHROME) {
          throw new IllegalArgumentException("Explicit Chrome profiles require browser=chrome (or auto)");
        }
        browser = "chrome";
      } else if (reusableProfile(sharedBrowser, headless, browser) != null) {
        profile = sharedBrowser.selectedProfile;
        browser = "chrome";
      }
      return startSelected(id, headless, browser, networkRecording, profile, fakeMedia, display);
    }
  }

  private static final String EPHEMERAL_SOURCE = "ephemeral";

  /**
   * The named profile of the running browser, for a start that names neither a profile nor another browser. Such a
   * start asks for any page, so it shares the open browser; the reply still says which profile that is. A throwaway
   * browser stays private to the tasks that asked for one.
   */
  static BrowserProfile reusableProfile(SharedBrowser current, boolean headless, String browser) {
    if (current == null || current.selectedProfile == null || current.ephemeralDir != null || current.headless != headless) {
      return null;
    }
    BrowserChoice choice = browser == null || browser.isBlank() ? BrowserChoice.AUTO : BrowserChoice.parse(browser);
    return choice == BrowserChoice.AUTO || choice == BrowserChoice.CHROME ? current.selectedProfile : null;
  }

  /** The commands that open a second browser without touching the running one. */
  static String separateBrowserHint() {
    int port = freePort(nexus.io.ai.browser.handler.PlaywrightHealthHandler.serverPort());
    return "For a separate browser, run `dsb server start --port " + port + "` and add `--base-url http://localhost:" + port
        + "` to every dsb command, start included.";
  }

  private static int freePort(int own) {
    int first = own > 0 ? own : 10049;
    for (int port = first + 1; port <= Math.min(first + 50, 65535); port++) {
      try (java.net.ServerSocket probe = new java.net.ServerSocket()) {
        probe.bind(new java.net.InetSocketAddress(port));
        return port;
      } catch (java.io.IOException taken) {
        // Try the next one.
      }
    }
    return first + 1;
  }

  /** Reuses the running throwaway browser, or prepares a new private directory for one. */
  private static BrowserProfile ephemeralProfile(boolean headless) {
    SharedBrowser current = sharedBrowser;
    if (current != null) {
      if (current.ephemeralDir == null) {
        throw new CommandRefusedException(ActionError.BROWSER_CONFIG_CONFLICT,
            "A non-ephemeral browser is already retained (" + current.describe() + ")",
            separateBrowserHint());
      }
      return current.selectedProfile;
    }
    try {
      Path root = Files.createTempDirectory("dsb-ephemeral-");
      Files.createDirectories(root.resolve("Default"));
      return new BrowserProfile(null, root.toString(), "Default", EPHEMERAL_SOURCE, true, null, EPHEMERAL_SOURCE);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Could not create an ephemeral profile: " + e.getMessage());
    }
  }

  /** Deletes a throwaway profile; failures are logged because the login data must not be silently kept. */
  static boolean deleteEphemeral(Path root) {
    if (root == null) {
      return true;
    }
    // Windows child processes can briefly retain file handles after Chrome exits.
    for (int attempt = 0; attempt < 21; attempt++) {
      if (Files.notExists(root)) {
        return true;
      }
      try {
        BrowserProfileService.deleteTree(root);
        return Files.notExists(root);
      } catch (RuntimeException e) {
        if (attempt == 20 || Thread.currentThread().isInterrupted()) {
          log.warn("Ephemeral profile was not fully deleted, remove it manually: {}", root, e);
          return false;
        }
        try {
          Thread.sleep(100);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
    }
    return false;
  }

  private long startSelected(Long id, boolean headless, String browser, Boolean networkRecording, BrowserProfile profile,
      Boolean fakeMedia, String display) {
    BrowserChoice requested = null;
    if (browser != null && !browser.isBlank()) {
      requested = BrowserChoice.parse(browser);
      if (requested == null) {
        throw new IllegalArgumentException("无法识别的浏览器类型：" + browser + "，可选值：" + BrowserChoice.choices());
      }
    }
    long taskId = id == null ? SnowflakeIdUtils.id() : id;
    if (INSTANCES.containsKey(taskId)) {
      throw new CommandRefusedException(ActionError.TASK_ALREADY_EXISTS, "该 id 已经有正在运行的浏览器实例：" + taskId,
          "直接复用这个任务；要新开就换一个 --id，或先 close 它。");
    }
    long startedAt = System.currentTimeMillis();
    // 「这份 profile 之前用过吗」必须在启动**之前**判断:启动之后目录一定存在,再问就永远是「用过」
    java.util.Set<String> existedBefore = profileDirsExistingBeforeLaunch(requested);
    if (profile != null && !EPHEMERAL_SOURCE.equals(profile.source())) {
      existedBefore.add(Path.of(profile.userDataDir()).toAbsolutePath().normalize().toString());
    }
    if (Boolean.TRUE.equals(fakeMedia) && BrowserChoice.resolve(requested).isFirefox()) {
      throw new IllegalArgumentException("fakeMedia only supports Chromium-family browsers (chrome/chromium/edge)");
    }
    SharedBrowser current = sharedBrowser;
    String wantedDisplay = display == null || display.isBlank() ? null : display.trim();
    SharedBrowser side = sideBrowser(headless, wantedDisplay, requested, profile, fakeMedia, current, existedBefore);
    SharedBrowser shared;
    if (side != null) {
      shared = side;
    } else {
      if (fakeMedia != null && current != null && current.fakeMedia != fakeMedia) {
        throw new CommandRefusedException(ActionError.BROWSER_CONFIG_CONFLICT, "fakeMedia=" + fakeMedia
            + " differs from the retained browser (" + current.describe() + "). Media flags are fixed at launch",
            "Omit fakeMedia to reuse the current browser; close it with closeBrowser=true once idle; or use another --port.");
      }
      if (wantedDisplay != null && current != null && !wantedDisplay.equals(current.display)) {
        throw new CommandRefusedException(ActionError.BROWSER_CONFIG_CONFLICT, "display=" + wantedDisplay
            + " differs from the retained browser (" + current.describe() + "). The display is fixed at launch",
            "Omit --display to reuse the current browser. A second browser on another display starts on this port"
                + " for the local Chrome without a selected or ephemeral profile and without fakeMedia; otherwise use another --port.");
      }
      if (current == null) {
        requireUsableDisplay(headless, wantedDisplay);
      } else {
        checkAccessibility(current);
      }
      pendingFakeMedia.set(Boolean.TRUE.equals(fakeMedia));
      pendingDisplay.set(wantedDisplay);
      try {
        shared = sharedBrowser(headless, requested, profile);
      } catch (RuntimeException | Error failure) {
        if (current == null && profile != null && EPHEMERAL_SOURCE.equals(profile.source())) {
          deleteEphemeral(Path.of(profile.userDataDir()));
        }
        throw failure;
      } finally {
        pendingFakeMedia.remove();
        pendingDisplay.remove();
      }
      if (shared != current) {
        shared.fakeMedia = Boolean.TRUE.equals(fakeMedia);
        shared.display = wantedDisplay != null ? wantedDisplay : (headless ? null : System.getenv("DISPLAY"));
        if (profile != null && EPHEMERAL_SOURCE.equals(profile.source())) {
          shared.ephemeralDir = Path.of(profile.userDataDir());
        }
      }
    }
    applyProfileHistory(shared, existedBefore);
    if (networkRecording != null) {
      // claimPage 会读这个字段决定「认领页签时挂不挂监听器」,所以必须在它之前写好
      pendingRecorderMode.set(networkRecording ? "on" : "off");
    } else {
      pendingRecorderMode.remove();
    }
    BrowserInstance instance;
    try {
      instance = newTaskInstance(taskId, shared);
    } finally {
      pendingRecorderMode.remove();
    }
    INSTANCES.put(taskId, instance);
    // 顺带做一次运行期产物的过期清理(browser.data.retentionDays>0 才生效,且每小时最多一次)。
    // 放在 start 里是因为它是唯一「一定会发生、又不在关键路径上」的时机:清理失败不影响任务。
    try {
      pruneExpiredArtifacts();
    } catch (RuntimeException ignored) {
      // 清理是尽力而为,绝不因为它让 start 失败
    }
    log.info("task {} 浏览器就绪(browser={}),耗时 {}ms", taskId, shared.resolvedType.id(),
        System.currentTimeMillis() - startedAt);
    return taskId;
  }

  /**
   * 只用于把 {@code start} 的 networkRecording 参数传进 {@link #newTaskInstance} 的短途信道
   *
   * <p>
   * 新实例是在 {@code newTaskInstance} 里创建、并在那里立刻 {@code claimPage} 的,而「要不要挂网络
   * 监听器」正是 claimPage 要判断的事。比起把参数一路加进四层调用,这里用一个线程局部的信箱:
   * 它在同一次 start 调用内写读、读完即清,不会跨请求串味。
   */
  private static final ThreadLocal<String> pendingRecorderMode = new ThreadLocal<>();

  /**
   * Chromium flags for fake media capture: auto-accept getUserMedia prompts and feed a synthetic
   * microphone/camera, so voice/video call flows work headless or on machines without devices.
   */
  static final List<String> FAKE_MEDIA_ARGS = List.of("--use-fake-ui-for-media-stream",
      "--use-fake-device-for-media-stream");

  /**
   * Carries the start-time fakeMedia choice into {@link #chromiumArgs()} during a launch.
   *
   * <p>
   * Same pattern as {@link #pendingRecorderMode}: launch runs synchronously under the class lock in
   * the calling thread, so the value is written and cleared within one start call.
   */
  /** Refuses a headed launch that cannot work, instead of failing later with a raw browser error. */
  private static void requireUsableDisplay(boolean headless, String display) {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    if (headless || display != null || !os.contains("linux")) {
      return;
    }
    String x11 = System.getenv("DISPLAY");
    String wayland = System.getenv("WAYLAND_DISPLAY");
    if ((x11 == null || x11.isBlank()) && (wayland == null || wayland.isBlank())) {
      throw new CommandRefusedException(ActionError.DISPLAY_UNAVAILABLE, "This service has no DISPLAY, so a headed browser cannot open",
          "Pass --display :1 (browserUse.start({display: \":1\"}) in a script) for an existing X/VNC session, or --headless when no one needs to see the window. \"display\": \":1\" in ~/.dsb/config.json makes it the default at the next server start.");
    }
  }

  /** Identifies how a browser is shown: {@code headless}, or {@code display:<X display>}. */
  static String browserKey(boolean headless, String display) {
    if (headless) {
      return "headless";
    }
    String shown = display != null ? display : System.getenv("DISPLAY");
    return "display:" + (shown == null || shown.isBlank() ? "default" : shown.trim());
  }

  /** Profile directory of a side browser, next to the managed Chrome profile. */
  static Path sideProfileDir(String key) {
    Path managed = ChromeBrowser.cdpManagedProfileDir();
    String suffix = key.replace("display:", "display-").replaceAll("[^A-Za-z0-9-]", "");
    return managed.resolveSibling(managed.getFileName() + "-" + suffix);
  }

  /** Whether two selections name the same profile. */
  static boolean sameProfile(BrowserProfile one, BrowserProfile other) {
    return one != null && other != null && sameUserData(one, Path.of(other.userDataDir()))
        && one.profileDirectory().equals(other.profileDirectory());
  }

  private static boolean sameUserData(BrowserProfile profile, Path dir) {
    return Path.of(profile.userDataDir()).toAbsolutePath().normalize().equals(dir.toAbsolutePath().normalize());
  }

  /**
   * The browser for a start that names a profile other than the one of the retained browser.
   *
   * <p>One Chrome runs per user data directory, so a profile that is already open is shared when it is
   * shown the same way and refused otherwise. Returns null when the main browser is the one to use.
   */
  private static SharedBrowser profileBrowser(boolean headless, String display, BrowserProfile profile, Boolean fakeMedia,
      SharedBrowser current) {
    for (SharedBrowser side : SIDE_BROWSERS.values()) {
      if (!sameUserData(profile, side.profileDir)) {
        continue;
      }
      if (sameProfile(profile, side.selectedProfile) && side.headless == headless && !Boolean.TRUE.equals(fakeMedia)
          && (display == null || display.equals(side.display))) {
        checkAccessibility(side);
        return side;
      }
      throw new CommandRefusedException(ActionError.BROWSER_CONFIG_CONFLICT,
          "This profile is already open in another configuration (" + side.describe() + ")",
          "Omit headless, display and fakeMedia to share it, or close that browser once its tasks are done.");
    }
    if (current == null || Boolean.TRUE.equals(fakeMedia) || sameUserData(profile, current.profileDir)) {
      return null;
    }
    return launchSide("profile:" + profile.userDataDir(), headless, display, profile, current);
  }

  /**
   * The browser for a start that differs from the retained one in profile, headless mode or display.
   *
   * <p>Returns null when the request fits the retained browser, or differs in something a side
   * browser cannot provide (browser type, an ephemeral profile, media flags); the normal path then
   * reuses the retained browser or explains the conflict. Side browsers always run the local Chrome
   * over CDP. One that differs only in how it is shown has its own managed profile, so logins made
   * in the main profile are not visible there.
   */
  private static SharedBrowser sideBrowser(boolean headless, String display, BrowserChoice requested,
      BrowserProfile profile, Boolean fakeMedia, SharedBrowser current, java.util.Set<String> existedBefore) {
    if (profile != null && !EPHEMERAL_SOURCE.equals(profile.source())) {
      return profileBrowser(headless, display, profile, fakeMedia, current);
    }
    if (profile != null || Boolean.TRUE.equals(fakeMedia) || BrowserChoice.resolve(requested) != BrowserChoice.CHROME) {
      return null;
    }
    String key = browserKey(headless, display);
    SharedBrowser existing = SIDE_BROWSERS.get(key);
    if (existing != null) {
      checkAccessibility(existing);
      return existing;
    }
    if (current == null || current.selectedProfile != null || current.ephemeralDir != null
        || current.resolvedType != BrowserChoice.CHROME || key.equals(browserKey(current.headless, current.display))) {
      return null;
    }
    Path dir = sideProfileDir(key).toAbsolutePath().normalize();
    if (Files.exists(dir)) {
      existedBefore.add(dir.toString());
    }
    try {
      Files.createDirectories(dir.resolve("Default"));
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Could not create the profile for " + key + ": " + e.getMessage());
    }
    return launchSide(key, headless, display, new BrowserProfile(null, dir.toString(), "Default", "side", true, null, key),
        current);
  }

  private static SharedBrowser launchSide(String key, boolean headless, String display, BrowserProfile selection,
      SharedBrowser current) {
    synchronized (PlaywrightService.class) {
      SharedBrowser existing = SIDE_BROWSERS.get(key);
      if (existing != null) {
        checkAccessibility(existing);
        return existing;
      }
      requireUsableDisplay(headless, display);
      pendingFakeMedia.set(false);
      pendingDisplay.set(display);
      SharedBrowser launched;
      try {
        launched = launchSelectedProfile(headless, selection);
      } finally {
        pendingFakeMedia.remove();
        pendingDisplay.remove();
      }
      launched.display = headless ? null : (display != null ? display : System.getenv("DISPLAY"));
      SIDE_BROWSERS.put(key, launched);
      log.info("Side browser {} started beside {} (profile {})", key, current.describe(), selection.userDataDir());
      return launched;
    }
  }

  /** Whether the task's browser runs headless; external hosts and unknown browsers count as headed. */
  static boolean isHeadless(BrowserInstance instance) {
    if (instance == null || instance.externalBrowser != null) {
      return false;
    }
    SharedBrowser owner = browserOf(instance);
    return owner != null && owner.headless;
  }

  /** The browser whose context a task uses: the shared one or a side browser. */
  static SharedBrowser browserOf(BrowserInstance instance) {
    SharedBrowser main = sharedBrowser;
    if (instance == null || instance.context == null) {
      return main;
    }
    if (main != null && main.context == instance.context) {
      return main;
    }
    for (SharedBrowser side : SIDE_BROWSERS.values()) {
      if (side.context == instance.context) {
        return side;
      }
    }
    return main;
  }

  private static Kv describeBrowser(SharedBrowser browser) {
    return Kv.by("type", browser.resolvedType.id()).set("engine", browser.engine.id())
        .set("profileDir", browser.profileDir.toAbsolutePath().toString()).set("headless", browser.headless)
        .set("display", browser.display).set("ephemeral", browser.ephemeralDir != null)
        .set("mode", browser.browser != null ? "cdp" : "managed");
  }

  private static final ThreadLocal<String> pendingDisplay = new ThreadLocal<>();
  private static final ThreadLocal<Boolean> pendingAccessibility = new ThreadLocal<>();

  private static void checkAccessibility(SharedBrowser retained) {
    Boolean requested = pendingAccessibility.get();
    if (requested == null) {
      return;
    }
    if (retained.accessibilityConfigured != requested) {
      throw new CommandRefusedException(ActionError.BROWSER_CONFIG_CONFLICT, "accessibility is fixed at Chrome launch",
          "Use the same accessibility setting, or use a separate service port.");
    }
    if (requested) {
      LinuxAccessibility.resolve(System.getenv()).requireRegistered(retained.process);
      retained.accessibilityNote = null;
    }
  }

  private static final ThreadLocal<Boolean> pendingFakeMedia = new ThreadLocal<>();

  // ==================== profile 的登录态来历 ====================

  /**
   * profile 目录里的标记文件:记下「上次是哪次启动、哪个引擎用的这份 profile」
   *
   * <p>放在 profile 目录里而不是别处,因为它描述的正是「这份 profile」;随 profile 一起被清掉也是对的。
   */
  static final String PROFILE_MARKER = ".dsh-browser-use-profile.json";

  /**
   * 启动前把「候选 profile 目录里已经有内容」的那些记下来
   *
   * <p>启动之后目录一定存在(浏览器自己会建),再问就永远是「用过」,所以必须在启动前问。
   * 判断口径是「目录存在**且非空**」:空目录(比如刚创建的临时目录)等于没有登录态。
   */
  private static java.util.Set<String> profileDirsExistingBeforeLaunch(BrowserChoice requested) {
    java.util.Set<String> existing = new java.util.HashSet<>();
    BrowserChoice type = BrowserChoice.resolve(requested);
    List<Path> candidates = new ArrayList<>();
    candidates.add(type.profileDir());
    candidates.add(ChromeBrowser.managedProfileDir());
    candidates.add(EdgeBrowser.managedProfileDir());
    candidates.add(ChromeBrowser.userDataDir());
    for (Path dir : candidates) {
      if (dir == null) {
        continue;
      }
      try {
        Path normalized = dir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
          continue;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(normalized)) {
          if (entries.findFirst().isPresent()) {
            existing.add(normalized.toString());
          }
        }
      } catch (IOException | RuntimeException e) {
        // 拿不到就当不存在:这只是「顺便优化一下提示语」,不该影响启动
      }
    }
    return existing;
  }

  /**
   * 记下这份 profile 的来历,并刷新标记文件
   *
   * <p>
   * <b>为什么要做这件事</b>:P6 那次踩坑是「默认引擎被配成了 firefox、而登录态都在 Chromium 的 profile 里」,
   * 于是 {@code start} 之后所有站点都退登录 —— 而回执里的 {@code engineHonored:true} 只说明参数被采纳了,
   * 不说明这份 profile 里有登录态。这里把「之前用过吗、上次是什么引擎」记在 {@link SharedBrowser} 上,
   * 由 {@code browserInfo} 写进回执。
   *
   * <p>用户自己的 Chrome profile 不写标记(那是人家的目录,不该塞私有文件);这种情况靠
   * {@code userProfile=true} 本身就能说明「登录态是用户日常那份」。
   */
  static void applyProfileHistory(SharedBrowser shared, java.util.Set<String> existedBefore) {
    if (shared == null || shared.profileDir == null || shared.profileSeenBefore != null) {
      return;
    }
    // This is launch provenance, not login state; task reuse must not rewrite it.
    if (shared.ephemeralDir != null) {
      shared.profileSeenBefore = false;
      return;
    }
    Path marker = shared.profileDir.resolve(PROFILE_MARKER);
    Kv recorded = readProfileMarker(marker);
    shared.previousProfileEngine = recorded == null ? null : recorded.getStr("engine");
    shared.previousProfileBrowser = recorded == null ? null : recorded.getStr("browser");
    boolean existed = existedBefore.contains(shared.profileDir.toAbsolutePath().normalize().toString());
    shared.profileSeenBefore = recorded != null || existed;
    if (shared.userProfile) {
      return;
    }
    writeProfileMarker(marker, shared.engine.id(), shared.resolvedType.id());
  }

  /** 读标记文件;不存在或读不出来都返回 null */
  private static Kv readProfileMarker(Path marker) {
    try {
      if (!Files.isRegularFile(marker)) {
        return null;
      }
      JSONObject json = JSON.parseObject(Files.readString(marker, StandardCharsets.UTF_8));
      return json == null ? null : new Kv().set((Map<String, Object>) json);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private static void writeProfileMarker(Path marker, String engine, String browser) {
    try {
      Files.createDirectories(marker.getParent());
      JSONObject json = new JSONObject();
      json.put("engine", engine);
      json.put("browser", browser);
      json.put("updatedAt", System.currentTimeMillis());
      Files.writeString(marker, json.toJSONString(), StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      log.debug("写 profile 标记失败:{}", e.getMessage());
    }
  }

  /**
   * 一句话说清「这份 profile 里有没有登录态」
   *
   * <p>{@code engineHonored:true} 只说明浏览器参数被采纳了;「这份 profile 之前用过吗」是另一件事,而这
   * 件事决定了「start 之后要不要重新登录」。所以这里把两者分开说清楚。
   */
  static String profileLoginNote(SharedBrowser browser) {
    if (browser == null) {
      return null;
    }
    StringBuilder note = new StringBuilder();
    if (browser.ephemeralDir != null) {
      note.append("本次浏览器使用新建的临时 profile；运行期间可共享登录状态，最后一个任务关闭后删除。是否已登录以目标网站为准。");
    } else if (browser.userProfile) {
      note.append("用的是用户自己的 Chrome profile(userProfile=true)；是否已登录以目标网站为准。");
    } else if (Boolean.FALSE.equals(browser.profileSeenBefore)) {
      note.append("启动前未发现该 profile 的既有内容；本次运行中的登录状态可供后续任务复用，是否已登录以目标网站为准。");
    } else if (browser.previousProfileEngine != null && !browser.previousProfileEngine.equals(browser.engine.id())) {
      note.append("引擎从 ").append(browser.previousProfileEngine).append(" 切到 ").append(browser.engine.id())
          .append(":两种引擎的 profile 格式不通用,**登录态不通用**,需要重新登录。");
    } else if (Boolean.TRUE.equals(browser.profileSeenBefore)) {
      note.append("这份 profile 之前用过(上次是 browser=")
          .append(browser.previousProfileBrowser == null ? "未知" : browser.previousProfileBrowser)
          .append(")；目录历史不代表网站已登录，请核对目标网站状态。");
    }
    if (browser.profileNote != null && !browser.profileNote.isEmpty()) {
      if (note.length() > 0) {
        note.append(' ');
      }
      note.append(browser.profileNote);
    }
    return note.length() == 0 ? null : note.toString();
  }

  /**
   * 共享浏览器:一个浏览器进程、一份 profile,多个任务共用
   *
   * <p>
   * 用哪个浏览器由 {@link #resolvedType} 记着(内置 Chromium / 本机 Chrome / 本机 Edge / Firefox,
   * 见 {@link BrowserChoice}):类型、可执行文件、profile 目录都是**浏览器级**属性,同一个浏览器进程
   * 不能中途换,所以换类型要等任务都关掉(见 {@link #sharedBrowser(boolean, BrowserChoice)})。
   *
   * <p>
   * 之所以不能再「一个任务一个浏览器」:用户数据目录天生是单例 —— 同一个 User Data 目录同时只允许
   * 一个浏览器进程,第二个进程会把命令行交给已有实例然后自己退出。所以「用用户自己的 profile」与
   * 「一个任务一个浏览器」只能二选一,这里选了前者。
   */
  static final class SharedBrowser {
    /** 浏览器实际使用的 profile 目录 */
    final Path profileDir;
    BrowserProfile selectedProfile;
    /** 实际使用的可执行文件;null 表示交给 Playwright 自己解析 */
    final Path executable;
    /** 用的是本机安装的 Google Chrome(而不是内嵌/Playwright 自带的 Chromium) */
    final boolean chrome;
    /** profileDir 是用户自己的 Chrome 用户数据目录 */
    final boolean userProfile;
    final boolean headless;
    /** 这次用的是哪个引擎(见 {@link BrowserEngine},由 {@link BrowserChoice} 决定) */
    final BrowserEngine engine;
    /**
     * 实际用的浏览器类型,已经落成确定的那个值({@code auto} 不会出现在这里)
     *
     * <p>请求方要 {@code auto} 时,这里记的是它最终落到的那个(本机 Chrome 或内置 Chromium),
     * 否则「这次到底用的哪个浏览器」就没法如实回报了。
     */
    final BrowserChoice resolvedType;
    /** 持久化上下文模式的启动参数;CDP 模式(自己拉 Chrome)下为 null */
    final LaunchPersistentContextOptions opts;
    /**
     * 这次启动用的页面视口策略(见 {@link BrowserViewport})
     *
     * <p>
     * 回执里要如实报出来:「页面上的视口」和「窗口里能看见的区域」对不对得上,决定了截图能不能代表
     * 用户所见,也决定了 {@code get_browser_state} 的 {@code viewport_height} 该怎么理解。
     */
    final BrowserViewport.Policy viewport;
    /** 没能用上用户 profile 时的原因,会一起返回给调用方 */
    final String profileNote;

    /**
     * 这份 profile 在这次启动**之前**就已经有内容了吗
     *
     * <p>
     * {@code start} 回执里的 {@code engineHonored:true} 只说明「浏览器参数被采纳了」,不说明「这份 profile 里
     * 有登录态」。实测踩过:服务端默认引擎被配成 firefox,而登录态都在 Chromium 那份 profile 里,于是
     * 「所有站点都退登录了」,但回执里没有任何线索。这个字段直接回答「这份 profile 之前用过吗」。
     *
     * <p>null 表示没测到(还没启动过或目录不可读)。
     */
    volatile Boolean profileSeenBefore;
    /** 上次用这份 profile 的引擎(读自 profile 目录里的标记文件);没记录过为 null */
    volatile String previousProfileEngine;
    /** 上次用这份 profile 的浏览器类型(读自标记文件);没记录过为 null */
    volatile String previousProfileBrowser;
    volatile BrowserContext context;
    /** CDP 模式(自己拉 Chrome)下的连接;托管 profile 模式为 null */
    volatile Browser browser;
    /** CDP 模式下我们自己拉起来的 Chrome 进程 */
    volatile Process process;
    /**
     * CDP 报回来的浏览器身份({@code Browser.getVersion} 的 {@code product},形如
     * {@code Chrome/154.0.8037.57})
     *
     * <p>
     * 存在的意义是**可自证**:回执里说 {@code mode:cdp} 只是我们自己的说法,而这个是浏览器亲口报的。
     * 「这次到底连上了哪个浏览器」在排查版本相关的问题时是最先要看的一行。null = 没连上或没取到。
     */
    volatile String cdpProduct;
    /** CDP 协议版本(例如 {@code 1.3}) */
    volatile String cdpProtocolVersion;
    /** CDP 库补设置的实际结果(下载目录 / 权限),成功与失败都写,进回执便于排查静默退化 */
    volatile List<String> cdpNotes;
    /** Launched with {@link PlaywrightService#FAKE_MEDIA_ARGS} (synthetic microphone/camera) */
    volatile boolean fakeMedia;
    // The flags are immutable even when AT-SPI registration could not be confirmed.
    boolean accessibilityConfigured;
    volatile String accessibilityNote;
    /** X display the browser window is on; null when headless or unknown. */
    volatile String display;
    /** Throwaway profile deleted when this browser closes; null for persistent profiles. */
    volatile Path ephemeralDir;
    /**
     * 接上时就已经存在的页签
     *
     * <p>
     * 用用户自己的 profile 时,Chrome 可能把上次的会话恢复出来 —— 那些页签是用户自己的,不属于任何
     * 任务,任何任务都不该认领它们(否则第一个任务会直接操作人家正在看的页面)。
     */
    final Set<Page> foreignPages = ConcurrentHashMap.newKeySet();

    SharedBrowser(Path profileDir, Path executable, boolean chrome, boolean userProfile, boolean headless,
        LaunchPersistentContextOptions opts, String profileNote, BrowserChoice resolvedType) {
      this.profileDir = profileDir;
      this.executable = executable;
      this.chrome = chrome;
      this.userProfile = userProfile;
      this.headless = headless;
      this.opts = opts;
      this.profileNote = profileNote;
      // 由 headless 推出来,不作为构造参数:多一个能传错的入口,迟早会有人传出一个和 headless 不一致的视口
      this.viewport = BrowserViewport.policy(headless);
      this.resolvedType = resolvedType == null ? BrowserChoice.resolve(null) : resolvedType;
      // 引擎由类型推出来,不单独记:两者能不一致的写法迟早会不一致
      this.engine = this.resolvedType.engine();
    }

    /**
     * 这次请求要的浏览器,是不是就是正在跑的这个
     *
     * <p>
     * 浏览器类型、引擎、有头/无头、可执行文件、profile 目录都是浏览器级别的属性,只有全对得上才能复用;
     * 对不上就得换一个进程(所以在任务运行中不能切换,见 {@link #sharedBrowser(boolean, BrowserChoice)})。
     *
     * @param requested 这次请求的类型;null 表示没指定(按配置里的默认值算)
     */
    boolean matches(boolean requestedHeadless, BrowserChoice requested) {
      return matches(requestedHeadless, requested, null);
    }

    boolean matches(boolean requestedHeadless, BrowserChoice requested, BrowserProfile selection) {
      BrowserChoice want = BrowserChoice.resolve(requested);
      if (resolvedType != want || engine != want.engine()) {
        return false;
      }
      if (headless != requestedHeadless) {
        return false;
      }
      if (!Objects.equals(executable, want.executable())) {
        return false;
      }
      if (selection != null || selectedProfile != null) {
        return selection != null && selectedProfile != null
            && Path.of(selection.userDataDir()).equals(Path.of(selectedProfile.userDataDir()))
            && selection.profileDirectory().equals(selectedProfile.profileDirectory());
      }
      Path configured = userProfile ? ChromeBrowser.userDataDir() : want.profileDir();
      return configured != null && configured.toAbsolutePath().normalize().equals(profileDir.toAbsolutePath().normalize());
    }

    /** 一句话说清「现在是哪个浏览器」,用在「不能中途切换」的报错里 */
    String describe() {
      return "browser=" + resolvedType.id() + "，headless=" + headless + "，fakeMedia=" + fakeMedia + "，display=" + display
          + "，profile=" + profileDir;
    }
  }

  /**
   * 拿共享浏览器,没有就起一个
   *
   * <p>
   * 浏览器类型、有头/无头、可执行文件、profile 目录都是浏览器级别的属性,同一个浏览器不能中途切换:
   * <ul>
   * <li>正在跑的浏览器与这次请求**完全一致** → 直接复用;没指定 profile 的请求沿用已打开的命名 profile(见 reusableProfile);</li>
   * <li>A configuration change requires explicitly closing the retained browser first.</li>
   * <li>不一致而还有任务在跑 → 明确报错,既不悄悄沿用旧配置,也不把别人的页签弄没。</li>
   * </ul>
   *
   * @param requested 这次请求的浏览器类型;null 表示没指定(按配置里的默认值算)
   */
  private static SharedBrowser sharedBrowser(boolean headless, BrowserChoice requested) {
    return sharedBrowser(headless, requested, null);
  }

  private static SharedBrowser sharedBrowser(boolean headless, BrowserChoice requested, BrowserProfile selection) {
    SharedBrowser current = sharedBrowser;
    if (current != null) {
      if (current.matches(headless, requested, selection)) {
        return current;
      }
      String reuse = current.headless != headless
          ? "Retry with " + (current.headless ? "--headless" : "--headful") + " to share it; a headless/headed pair of the"
              + " local Chrome can run side by side on this port when neither selects a profile or fakeMedia; "
          : "";
      throw new CommandRefusedException(ActionError.BROWSER_CONFIG_CONFLICT,
          "Browser configuration differs from the retained browser (" + current.describe() + ")",
          reuse + separateBrowserHint());
    }
    synchronized (PlaywrightService.class) {
      if (sharedBrowser == null) {
        launchState = Kv.by("startedAt", System.currentTimeMillis()).set("headless", headless)
            .set("browser", BrowserChoice.resolve(requested).id())
            .set("note", "正在启动共享浏览器:首次使用(或 Playwright 升级后)驱动会先下载/升级它管理的浏览器,"
                + "实测数百 MB、可能十几分钟,这一步不受 browser.launch.timeoutMs 约束,start 在它结束前不会返回;"
                + "服务端日志里能看到 Downloading ... 进度");
        try {
          sharedBrowser = selection == null ? launchSharedBrowser(headless, requested) : launchSelectedProfile(headless, selection);
        } finally {
          launchState = null;
        }
      }
      return sharedBrowser;
    }
  }

  /**
   * 起浏览器:按 {@link BrowserChoice} 分成几条路
   *
   * <p>
   * 共同点是「托管 profile + 持久化上下文」,差别只在用哪个可执行文件、哪份 profile,以及要不要走
   * 「用户自己的 Chrome profile + CDP」那条路:
   * <ul>
   * <li><b>firefox</b>:Playwright 自带的那份 Firefox,没有 CDP、没有 {@code --profile-directory};</li>
   * <li><b>edge</b>:本机 Edge + Edge 自己一份托管 profile(Edge 打不开 Chrome 的 profile);</li>
   * <li><b>chromium</b>:内置 Chromium(发行包内嵌,开发态是 Playwright 自带的那份),不碰本机 Chrome;</li>
   * <li><b>chrome</b>:本机 Google Chrome,必要时走 CDP(见 {@link #launchOverCdp});</li>
   * <li><b>auto</b>(不传 {@code browser} 时的默认):本机 Chrome 优先,没装退回内置 Chromium,并把原因放进
   * {@code start} 返回的 {@code data.browser.note} —— 与以前的版本完全一致。</li>
   * </ul>
   *
   * <p>
   * 显式的 {@code chrome} / {@code edge} 与 {@code auto} 的关键差别是**不悄悄退让**:明明要了 Edge 却起了
   * Chrome,页面表现不一样,事后很难查,所以这条路直接失败并说清怎么改(见
   * {@link BrowserChoice#notFoundMessage()})。
   *
   * @param requested 这次请求的浏览器类型;null 表示没指定(按配置里的默认值算)
   */
  private static SharedBrowser launchSelectedProfile(boolean headless, BrowserProfile selection) {
    Path root = Path.of(selection.userDataDir());
    BrowserProfileService.requireIdle(root, selection.source().equals("managed") || selection.source().equals("side"));
    Path executable = ChromeBrowser.executablePath();
    if (executable == null) {
      throw new IllegalStateException(BrowserChoice.CHROME.notFoundMessage());
    }
    SharedBrowser result = launchOverCdp(executable, root, selection.source().equals("chrome"), headless,
        "Explicit profile selection; fallback is disabled", BrowserChoice.CHROME, selection.profileDirectory());
    result.selectedProfile = selection;
    return result;
  }

  private static SharedBrowser launchSharedBrowser(boolean headless, BrowserChoice requested) {
    BrowserChoice type = BrowserChoice.resolve(requested);
    if (type.isFirefox()) {
      return launchFirefox(headless);
    }
    if (type.isEdge()) {
      return launchEdge(headless);
    }
    return launchChromiumFamily(headless, requested);
  }

  /**
   * Firefox:Playwright 自带的那份,配同一份托管 profile
   *
   * <p>
   * 这条路没有「本机安装的 Chrome / 用户自己的 profile / CDP」这些概念:Playwright 的 Firefox 是一份
   * 打过补丁的构建(走 juggler 协议),本机装的普通 Firefox 接不上,所以能用上的只有它自己那份。
   */
  private static SharedBrowser launchFirefox(boolean headless) {
    Path firefox = BrowserEngine.firefoxExecutablePath();
    String note = firefox == null
        ? "browser=firefox：使用 Playwright 自带的 Firefox（本机安装的普通 Firefox 接不上 Playwright 的 juggler 协议，所以不复用）"
        : null;
    log.info("启动 Firefox（browser=firefox）：profileDir={}, headless={}", BrowserChoice.FIREFOX.profileDir(), headless);
    return launch(firefox, BrowserChoice.FIREFOX.profileDir(), false, headless, note, null, BrowserChoice.FIREFOX);
  }

  /**
   * Edge:本机安装的 Microsoft Edge + Edge 自己一份托管 profile
   *
   * <p>
   * 没装就明确失败,不回退 —— 想要别的浏览器请显式改 {@code browser}(见 {@link BrowserChoice#choices()})。
   */
  private static SharedBrowser launchEdge(boolean headless) {
    Path edge = EdgeBrowser.executablePath();
    if (edge == null) {
      throw new IllegalStateException(BrowserChoice.EDGE.notFoundMessage());
    }
    Path profileDir = BrowserChoice.EDGE.profileDir();
    // 全新的空 profile 目录会让 Edge 走首启引导(向导页/默认浏览器询问),补一个哨兵文件跳过它
    EdgeBrowser.prepareProfileDir(profileDir);
    String note = "browser=edge：使用本机安装的 Microsoft Edge（profile 是 Edge 自己一份，与本机 Chrome 那份不通用）";
    log.info("启动 Microsoft Edge（browser=edge）：executable={}, profileDir={}, headless={}", edge, profileDir,
        headless);
    // 走「自己拉进程 + CDP」那条路,而不是 Playwright 的 launchPersistentContext:后者用管道调试,
    // 而 Edge 配上沙箱时管道启动会立刻退出(见 chromiumSandbox 的说明)
    return launchOverCdp(edge, profileDir, false, headless, note, BrowserChoice.EDGE);
  }

  /**
   * Chromium 系:内置 Chromium、本机 Chrome,以及 {@code auto} 的「本机 Chrome 优先」这条路
   *
   * <p>
   * <b>本机 Chrome 一律走 CDP</b>(见 {@link #launchOverCdp}):自己拉进程 + {@code --remote-debugging-port}
   * + {@code connectOverCDP}。理由有三条,按重要性排:
   * <ol>
   * <li><b>再没有「必须先关掉 Chrome」这个限制</b>:CDP 用的是一份**托管 profile**
   * ({@code ~/.config/browseruse/profiles/shared-default}),不是用户日常那份 {@code User Data},
   * 所以和你正开着的 Chrome 不抢目录;而走 Playwright 的 {@code launchPersistentContext} 时,pipe 调试
   * 在默认用户数据目录上会被 Chrome 136+ 拒绝(见 {@link ChromeLauncher});</li>
   * <li>CDP 那条路不套视口模拟,页面尺寸天然跟着窗口走 —— 正好是默认想要的 {@code browser.viewport=window}
   * 语义,不必再靠 {@code noDefaultViewport} 绕;</li>
   * <li>下载目录、权限、UA 这些本来由 {@code LaunchPersistentContextOptions} 在创建时一次性给好的东西,
   * 改由我们自己用 CDP 命令补(见 {@link CdpLaunchSupport}),补不上的地方会明确写日志,不会静默退化。</li>
   * </ol>
   *
   * <p>
   * <b>内置 Chromium 仍走 Playwright 持久化上下文</b>:它不需要「本机安装」这个概念,开发态还没有内嵌
   * 可执行文件(交给 Playwright 自己解析),换成自己拉进程反而多一份要维护的启动逻辑。
   *
   * <p>
   * {@code useUserProfile} 只对本机 Chrome 有意义,而且打开它之后用的是**用户自己的 User Data**,
   * 与上面那份 {@code shared-default} 是两回事:内置 Chromium 没有用户数据目录这个概念,Edge 走它自己
   * 的方法。
   */
  private static SharedBrowser launchChromiumFamily(boolean headless, BrowserChoice requested) {
    BrowserChoice type = BrowserChoice.resolve(requested);
    if (type == BrowserChoice.CHROMIUM) {
      Path bundled = BundledBrowser.executablePath();
      String note;
      if (requested == BrowserChoice.CHROMIUM) {
        note = bundled == null
            ? "browser=chromium：开发态没有内嵌 Chromium，用 Playwright 自带的 Chromium（首次使用会自动下载）"
            : "browser=chromium：使用内置 Chromium，不使用本机安装的 Google Chrome";
      } else {
        // 只有 auto 会走到这里:本机没有可用的 Chrome,按老规矩退回内置 Chromium
        note = "没有找到本机安装的 Google Chrome，改用内嵌/Playwright 自带的 Chromium";
      }
      return launch(bundled, BrowserChoice.CHROMIUM.profileDir(), false, headless, note, null, BrowserChoice.CHROMIUM);
    }

    // 到这里 type 一定是 CHROME:显式要了本机 Chrome,或者在 auto 下这台机器上确实有 Chrome
    Path chrome = ChromeBrowser.executablePath();
    if (chrome == null) {
      throw new IllegalStateException(BrowserChoice.CHROME.notFoundMessage());
    }
    Path userDataDir = !ChromeBrowser.useUserProfile() ? null : ChromeBrowser.userDataDir();
    boolean userProfileFallback = ChromeBrowser.profileFallback();
    String note = null;
    if (userDataDir == null && ChromeBrowser.useUserProfile()) {
      note = "没有找到 Google Chrome 的用户数据目录，改用托管 profile";
    } else if (userDataDir != null && ChromeBrowser.profileInUse(userDataDir)) {
      note = "Google Chrome 正在运行，用户 profile 被占用，改用托管 profile（关掉 Chrome 后重新 start 即可用上用户 profile）";
      userDataDir = null;
    }

    if (userDataDir != null) {
      try {
        return launchOverCdp(chrome, userDataDir, true, headless, null, BrowserChoice.CHROME);
      } catch (RuntimeException e) {
        if (!userProfileFallback) {
          throw e;
        }
        note = "用用户 profile 启动失败，改用托管 profile：" + briefMessage(e.getMessage())
            + profileBusyHint(e);
        log.warn("用 Google Chrome 用户 profile 启动失败,改用托管 profile:{}", briefMessage(e.getMessage()));
      }
    } else if (note != null && !userProfileFallback) {
      throw new IllegalStateException("无法使用 Google Chrome 用户 profile：" + note
          + "（browser.chrome.profileFallback=false 时不会退回托管 profile）");
    }
    // 默认(以及用户 profile 不可用时的退路):托管 profile + CDP。这份 profile 固定是
    // ~/.config/browseruse/profiles/shared-default,和你日常那份 Chrome 互不干扰
    Path cdpProfile = ChromeBrowser.cdpManagedProfileDir();
    if (isLinux()) {
      BrowserProfileService.requireIdle(cdpProfile, true);
    }
    String cdpNote = note == null
        ? "browser=chrome：走 CDP（自己拉进程 + --remote-debugging-port + connectOverCDP），"
            + "profile=" + cdpProfile + "（托管 profile，与用户日常那份 Chrome 互不干扰）"
        : note + "；改走 CDP + 托管 profile " + cdpProfile;
    try {
      return launchOverCdp(chrome, cdpProfile, false, headless, cdpNote, BrowserChoice.CHROME);
    } catch (ChromeLauncher.ExitedEarlyException e) {
      // 「启动后立即退出」在这条路上只有一个现实原因:这份托管 profile 已经被另一个 Chrome 占着,
      // 新进程把命令行交给它然后自己退出(实测退出码 21、且**没有任何输出** —— 输出被那个已有实例吃掉了,
      // 所以只看 ChromeLauncher 的报错会得到一句「(Chrome 没有输出)」,完全指不到方向)。
      // 这台机器上常见来源:上一次服务被强杀留下的孤儿浏览器,或者人手工开的调试实例(带 --remote-debugging-port)。
      throw new IllegalStateException("用 CDP 启动 Chrome 失败（profile=" + cdpProfile + "）：" + e.getMessage()
          + profileBusyHint(e)
          + "；这个 profile 是本服务的托管 profile，正常只可能被「上一次没退干净的 Chrome」或「手工开的调试实例」占着。"
          + "先关掉占着它的那个 Chrome（Get-Process chrome 看哪个进程的命令行里带这个 profile 目录），再重新 start",
          e);
    }
  }

  /**
   * 自己拉进程、再用 CDP 接上
   *
   * <p>
   * 走这条路而不是 Playwright 的 {@code launchPersistentContext},是因为那条路用
   * {@code --remote-debugging-pipe}:
   * <ul>
   * <li>本机 Chrome 的用户 profile:Chrome 136 起拒绝在默认用户数据目录上用 pipe 调试,只能换成
   * {@code --remote-debugging-port}(见 {@link ChromeLauncher});</li>
   * <li>本机 Edge:开沙箱时 pipe 启动会让 Edge 立刻退出,换端口就正常(见
   * {@link #chromiumSandbox(BrowserChoice)})。</li>
   * </ul>
   *
   * <p>
   * 代价是拿不到 Playwright 持久化上下文那些便利(视口、下载目录、HTTP 认证都要在创建时给),所以视口与
   * 弹窗相关的东西改成启动参数,见 {@link #cdpArgs(boolean, BrowserChoice)};HTTP 认证凭据
   * ({@code set_credentials})在这条路上用不了,调用时会明确失败。
   *
   * @param executable  要拉起来的浏览器可执行文件
   * @param profileDir  用户数据目录(Chrome 的用户 profile,或 Edge 自己那份托管 profile)
   * @param userProfile 这次用的是不是用户自己的 Chrome profile(决定要不要认领已有页签、要不要带
   *                    {@code --profile-directory})
   * @param type        浏览器类型:决定额外启动参数取哪一份、以及返回里的 {@code type}
   */
  private static SharedBrowser launchOverCdp(Path executable, Path profileDir, boolean userProfile, boolean headless,
      String profileNote, BrowserChoice type) {
    return launchOverCdp(executable, profileDir, userProfile, headless, profileNote, type, null);
  }

  private static SharedBrowser launchOverCdp(Path executable, Path profileDir, boolean userProfile, boolean headless,
      String profileNote, BrowserChoice type, String explicitDirectory) {
    List<String> args = cdpArgs(headless, type);
    // --profile-directory 是**用户数据目录**里的概念:只有用用户自己那份 Chrome profile 时才传。
    // 托管 profile(Edge 那份、以及本机 Chrome 的 shared-default)下传它只会多一层同名子目录
    if (explicitDirectory != null) {
      args.add("--profile-directory=" + explicitDirectory);
    } else if (userProfile) {
      args.addAll(type.profileArgs());
    }
    List<String> extra = type.extraArgs();
    if (explicitDirectory != null) {
      for (String arg : extra) {
        if (arg.startsWith("--user-data-dir") || arg.startsWith("--profile-directory")) {
          throw new IllegalArgumentException("Extra browser arguments must not override an explicit profile");
        }
      }
    }
    // Decide before seeding the prefs: a seeded profile no longer looks new.
    if (isLinux() && !userProfile && extra.stream().noneMatch(arg -> arg.startsWith("--password-store"))
        && usesBasicPasswordStore(profileDir)) {
      args.add("--password-store=basic");
    }
    args.addAll(extra);
    if (!userProfile && explicitDirectory == null) {
      seedAutomationPrefs(profileDir);
    }
    Boolean requested = pendingAccessibility.get();
    LinuxAccessibility accessibility = null;
    String accessibilityNote = null;
    if (LinuxAccessibility.shouldEnable(requested, isLinux(), headless, type, pendingDisplay.get(), System.getenv())) {
      try {
        accessibility = LinuxAccessibility.resolve(System.getenv());
      } catch (IllegalStateException unavailable) {
        if (Boolean.TRUE.equals(requested) || Thread.currentThread().isInterrupted()) {
          throw unavailable;
        }
        accessibilityNote = unavailable.getMessage();
      }
    }
    ChromeLauncher.Launched launched = ChromeLauncher.launch(executable, profileDir, args, CDP_LAUNCH_TIMEOUT_MS,
        pendingDisplay.get(), accessibility);
    try {
      Browser browser = playwright().chromium().connectOverCDP(launched.endpoint(),
          new BrowserType.ConnectOverCDPOptions().setTimeout(CDP_CONNECT_TIMEOUT_MS));
      List<BrowserContext> contexts = browser.contexts();
      if (contexts.isEmpty()) {
        throw new IllegalStateException("连上了浏览器,但没拿到默认浏览器上下文");
      }
      BrowserContext context = contexts.get(0);
      log.info("已接上浏览器(自己拉进程 + CDP):browser={}, profile={}, 调试端点 {}", type.id(), profileDir,
          launched.endpoint());

      SharedBrowser shared = new SharedBrowser(profileDir, executable, type.isGoogleChrome(), userProfile, headless,
          null, profileNote, type);
      shared.browser = browser;
      shared.process = launched.process();
      shared.accessibilityConfigured = accessibility != null;
      shared.accessibilityNote = accessibilityNote;
      if (accessibility != null) {
        try {
          accessibility.requireRegistered(shared.process);
        } catch (IllegalStateException unavailable) {
          if (Boolean.TRUE.equals(requested) || Thread.currentThread().isInterrupted() || !shared.process.isAlive()) {
            throw unavailable;
          }
          shared.accessibilityNote = unavailable.getMessage();
        }
      }
      shared.context = context;
      // 用自己写的 CDP 库把 launch 期设置补齐(下载目录 / 权限),并记下浏览器亲口报的身份
      CdpLaunchSupport.record(shared, CdpLaunchSupport.apply(launched.endpoint(), type, profileDir, context));
      // CDP 模式下**一律不认领接上时已经存在的页签**,任务宁可自己新开一个,原因有两个:
      // 1. 用用户 profile 时,那些页签是用户自己的(可能恢复了上次的会话),任何任务都不该动;
      // 2. 自己拉进程时,浏览器启动时那个页签(新标签页/会话恢复)会被它自己的启动流程换掉 ——
      //    实测认领它之后第一个 go_to_url 会报「Frame has been detached」。
      shared.foreignPages.addAll(context.pages());
      if (!shared.foreignPages.isEmpty()) {
        log.info("接上时已有 {} 个页签,不会被任何任务认领(任务各自新开页签)", shared.foreignPages.size());
      }
      browser.onDisconnected(disconnected -> onSharedBrowserClosed(shared));
      return shared;
    } catch (RuntimeException e) {
      ChromeLauncher.stop(launched.process());
      throw e;
    }
  }

  /**
   * Whether a managed profile keeps its cookie key out of the desktop keyring
   *
   * <p>
   * On a Linux desktop Chrome asks the keyring for its encryption key at startup. When the keyring is
   * locked (remote desktops, automatic login) an unlock dialog appears and every page hangs until
   * somebody answers it. A new profile therefore uses the basic store and is marked with a file. A
   * profile without the mark may hold cookies encrypted with the keyring key, and changing the store
   * would sign the user out everywhere, so it stays as it is.
   */
  static boolean usesBasicPasswordStore(Path profileDir) {
    Path marker = profileDir.resolve(BASIC_STORE_MARKER);
    if (Files.exists(marker)) {
      return true;
    }
    if (Files.exists(profileDir.resolve("Local State")) || Files.exists(profileDir.resolve("Default"))) {
      return false;
    }
    try {
      Files.createDirectories(profileDir);
      Files.writeString(marker, "");
      return true;
    } catch (IOException e) {
      log.warn("Cannot mark the profile for the basic password store: {}", e.getMessage());
      return false;
    }
  }

  /**
   * Turn off password manager UI in a managed profile before Chrome starts
   *
   * <p>
   * The password breach dialog ("Change your password") and the save-password bubble are browser-native:
   * the DOM cannot see them, yet they swallow trusted mouse input, so logging in with a test password
   * silently blocks every later native click. {@code --disable-features=PasswordLeakDetection} is ignored
   * by current Chrome, so the profile prefs are set instead. Only managed profiles are touched; the
   * user's own Chrome profile keeps its settings. Best-effort: a failure is logged and never blocks start.
   */
  static void seedAutomationPrefs(Path profileDir) {
    Path prefsFile = profileDir.resolve("Default").resolve("Preferences");
    try {
      JSONObject prefs = Files.exists(prefsFile)
          ? JSON.parseObject(Files.readString(prefsFile, StandardCharsets.UTF_8))
          : new JSONObject();
      if (prefs == null) {
        prefs = new JSONObject();
      }
      JSONObject profile = prefs.getJSONObject("profile");
      if (profile == null) {
        profile = new JSONObject();
        prefs.put("profile", profile);
      }
      boolean changed = !Boolean.FALSE.equals(prefs.getBoolean("credentials_enable_service"))
          || !Boolean.FALSE.equals(profile.getBoolean("password_manager_enabled"))
          || !Boolean.FALSE.equals(profile.getBoolean("password_manager_leak_detection"));
      if (!changed) {
        return;
      }
      prefs.put("credentials_enable_service", false);
      profile.put("password_manager_enabled", false);
      profile.put("password_manager_leak_detection", false);
      Files.createDirectories(prefsFile.getParent());
      Files.writeString(prefsFile, prefs.toJSONString(), StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      log.warn("Could not disable password manager prefs in {} (dialogs may block native clicks): {}", prefsFile,
          briefMessage(e.getMessage()));
    }
  }

  /**
   * 「启动后立即退出」时补一句最可能的原因
   *
   * <p>
   * 这个失败几乎只有一个来源:那个 profile 上已经有一个浏览器在运行,新进程把命令行交给它然后自己退出。
   * 命令行读得到时 {@link ChromeBrowser#profileInUse(Path)} 会提前拦住,读不到时只能走到这里 —— 所以
   * 这句话是调用方唯一能得到的解释,不能只丢一句「进程退出码 0」。
   */
  private static String profileBusyHint(RuntimeException e) {
    if (e instanceof ChromeLauncher.ExitedEarlyException) {
      return "（这个 profile 上很可能已经有一个浏览器在运行：新进程会把命令行交给它然后自己退出。"
          + "关掉之后重新 start 就能用上用户 profile）";
    }
    return "";
  }

  /**
   * 真正启动浏览器(托管 profile 路径):参数已经算好,这里只负责 launchPersistentContext 与上下文级监听
   *
   * @param executable 这次要用的浏览器可执行文件;null 表示交给 Playwright 自己解析(内置 Chromium 在
   *                   开发态、内置 Firefox 都是这条路)
   * @param type       这次用的浏览器类型,决定引擎、启动参数体例,以及返回里的 {@code browser}
   */
  private static SharedBrowser launch(Path executable, Path profileDir, boolean userProfile, boolean headless,
      String profileNote, LaunchPersistentContextOptions existingOptions, BrowserChoice type) {
    BrowserChoice resolved = type == null ? BrowserChoice.resolve(null) : type;
    LaunchPersistentContextOptions opts = existingOptions != null ? existingOptions
        : resolved.isFirefox() ? buildFirefoxOptions(headless, executable)
            : buildOptions(headless, executable, userProfile, resolved);
    try {
      Files.createDirectories(profileDir);
    } catch (IOException e) {
      // 以前这里只打一条 WARN 就继续往下走,结果是「真正的原因只出现在服务端日志里,而调用方
      // 只能看到一个与原因无关的失败」—— 实测在受限环境(目录不可写)下 profile 建不出来,
      // start 会一直不返回,拿到回执的人完全看不出是权限问题。托管 profile 建不出来就没有
      // 可用的浏览器,所以这里直接快速失败,把路径、原因和改法一起交出去。
      throw new IllegalStateException("无法创建 profile 目录 " + profileDir + ":" + e.getMessage()
          + "(托管 profile 建不出来就起不了浏览器;请确认这个目录存在且可写,"
          + "或用 -Dbrowser.profileDir / start-server 的 --profile-dir 换一个可写目录)", e);
    }
    log.info("启动浏览器:browser={}, engine={}, executable={}, profileDir={}, 用户 profile={}, headless={}",
        resolved.id(), resolved.engine().id(), executable, profileDir, userProfile, headless);
    BrowserContext context = launchContext(profileDir, opts, resolved.engine());
    SharedBrowser browser = new SharedBrowser(profileDir, executable, resolved.isGoogleChrome(), userProfile,
        headless, opts, profileNote, resolved);
    browser.context = context;
    context.onClose(closed -> onSharedBrowserClosed(browser));
    return browser;
  }

  private static void forgetExitedChrome(SharedBrowser browser) {
    if (browser != null && browser.chrome && !browser.userProfile && browser.process != null && !browser.process.isAlive()) {
      onSharedBrowserClosed(browser);
    }
  }

  /**
   * 共享浏览器被关掉:最后一个窗口被人工关掉、浏览器崩了,或者我们自己 close
   *
   * <p>
   * 页签跟着浏览器一起没了,所以把所有任务一起清掉,下一次 {@code start} 会重新拉起浏览器。这里
   * **不抢类锁**:主动 {@code context.close()} 时这个回调是在关闭流程里触发的,抢锁会和调用方互相等待。
   */
  private static void onSharedBrowserClosed(SharedBrowser browser) {
    if (sharedBrowser == browser) {
      sharedBrowser = null;
    }
    SIDE_BROWSERS.values().remove(browser);
    for (BrowserInstance instance : INSTANCES.values()) {
      if (instance.context == browser.context) {
        instance.detached = true;
        INSTANCES.remove(instance.id, instance);
        log.info("浏览器已关闭,任务 {} 一并移除", instance.id);
      }
    }
  }

  /**
   * 给任务分配页签
   *
   * <p>
   * Always open a task-owned page; existing pages may belong to the user.
   */
  private BrowserInstance newTaskInstance(long taskId, SharedBrowser browser) {
    BrowserContext context = browser.context;
    Page page = context.newPage();
    BrowserInstance instance = new BrowserInstance(taskId, context, page, browser.profileDir, browser.opts);
    String pending = pendingRecorderMode.get();
    if (pending != null) {
      instance.recorderMode = pending;
    }
    claimPage(instance, page);
    if (!browser.headless) {
      // In CDP mode the task page opens in a new window behind the startup window. An occluded window
      // silently drops trusted mouse input (native/mouse clicks report ok but no DOM event fires),
      // so raise the task page once it is claimed.
      try {
        page.bringToFront();
      } catch (PlaywrightException e) {
        log.debug("bringToFront for task {} failed: {}", taskId, briefMessage(e.getMessage()));
      }
    }
    return instance;
  }

  /**
   * 把一个页签划给某个任务
   *
   * <p>
   * 新开的页签(弹窗、new_tab、最后一个页签被人工关掉后的补页签)都要走这里:登记归属、挂监听、
   * 补上任务已经注册过的路由规则。重复认领同一个页签是安全的,监听不会挂两遍。
   */
  private void claimPage(BrowserInstance instance, Page page) {
    if (instance.detached || page == null || !instance.pages.add(page)) {
      return;
    }
    // 屏蔽 navigator.webdriver:每个页签都要挂一次,弹窗也算
    try {
      page.addInitScript("Object.defineProperty(navigator, 'webdriver', {get: () => false});");
    } catch (PlaywrightException e) {
      log.debug("挂载 webdriver 屏蔽脚本失败:{}", briefMessage(e.getMessage()));
    }
    attachListeners(instance, page);
    // 网络记录默认仍是「认领就挂」(见 KEY_NETWORK_RECORD 里为什么没有把默认改成 lazy):
    // get_requests 一族是回看语义,挂晚了就等于没有。想彻底躲开那一族伪故障就把
    // browser.network.record 设成 off(或 start 时 networkRecording=false);
    // 设成 lazy 时,只要这个任务已经挂过监听器,新页签也要补挂,否则多页签任务只有第一个页签有记录。
    String mode = networkRecordModeFor(instance);
    if ("on".equals(mode) || (instance.recorderAttached && !"off".equals(mode))) {
      attachRequestRecorder(instance, page);
    }
    applyRoutes(instance, page);
    if (instance.page == null || instance.page.isClosed()) {
      instance.page = page;
    }
  }

  /** 任务自己的页签,顺序与浏览器里的顺序一致(索引即 switch_tab 的 pageIndex) */
  static List<Page> pagesOf(BrowserInstance instance) {
    List<Page> all = instance.context.pages();
    if (instance.pages.size() > all.size()) {
      // 页签被外部关掉后清掉残留引用,避免集合无限增长
      instance.pages.retainAll(new HashSet<>(all));
    }
    List<Page> mine = new ArrayList<>();
    for (Page page : all) {
      if (instance.pages.contains(page)) {
        mine.add(page);
      }
    }
    return mine;
  }

  /**
   * 这次任务实际用的浏览器与 profile,放在 {@code start} 的返回里,便于确认有没有用上用户的登录态
   *
   * <p>
   * {@code type} 是实际用的浏览器类型(见 {@link BrowserChoice},{@code auto} 已经落成确定值),
   * {@code chrome} 表示「用的是不是本机安装的 Google Chrome」,{@code userProfile} 表示「用的是不是用户
   * 自己那份 Chrome profile(现成的登录态)」,{@code mode} 是 {@code cdp} / {@code managed}。
   */
  public Kv externalObservation(BrowserInstance instance) {
    Kv identity = new Kv();
    identity.putAll(instance.externalIdentity);
    Kv page = Kv.by("observedAt", java.time.Instant.now().toString());
    try {
      page.set("currentUrl", instance.page.url()).set("title", instance.page.title()).set("available", true);
    } catch (RuntimeException unavailable) {
      page.set("available", false);
    }
    return identity.set("page", page);
  }

  public Kv browserInfo(Long taskId) {
    BrowserInstance instance = INSTANCES.get(taskId);
    SharedBrowser browser = browserOf(instance);
    if (instance != null && instance.externalIdentity != null) { return externalObservation(instance); }
    if (instance == null || browser == null) {
      return null;
    }
    Kv info = Kv.by("chrome", browser.chrome).set("userProfile", browser.userProfile)
        .set("engine", browser.engine.id())
        // 这次实际用的浏览器类型:已经落成确定的值(auto 不会出现在这里),觉得「怎么不是我用惯的那个」
        // 时先看它
        .set("type", browser.resolvedType.id())
        .set("profileDir", browser.profileDir.toAbsolutePath().toString())
        .set("headless", browser.headless)
        .set("fakeMedia", browser.fakeMedia)
        .set("accessibility", browser.accessibilityConfigured && browser.accessibilityNote == null)
        .set("accessibilityNote", browser.accessibilityNote)
        .set("display", browser.display)
        .set("ephemeral", browser.ephemeralDir != null)
        // cdp =自己拉进程 + --remote-debugging-port + connectOverCDP(本机 Chrome / Edge 都走这条),
        // managed = Playwright 的持久化上下文(内置 Chromium / Firefox)
        .set("mode", browser.browser != null ? "cdp" : "managed");
    // CDP 亲口报的浏览器身份,以及我们用 CDP 库补了哪些 launch 期设置(补失败的也在这)
    if (browser.cdpProduct != null || browser.cdpProtocolVersion != null) {
      Kv cdp = Kv.by("product", browser.cdpProduct).set("protocolVersion", browser.cdpProtocolVersion);
      if (browser.cdpNotes != null && !browser.cdpNotes.isEmpty()) {
        cdp.set("notes", browser.cdpNotes);
      }
      info.set("cdp", cdp);
    }
    // 页面视口:跟随真实窗口(window)还是钉死一个尺寸(fixed 1484x1019)。它决定 screenshot 能不能代表
    // 用户所见,也决定 get_browser_state 里的 viewport_height 该怎么理解 —— 所以必须如实回报
    info.set("viewport", Kv.by("mode", browser.viewport.mode).set("size", browser.viewport.describe())
        .set("note", browser.viewport.note));
    if (browser.resolvedType.isGoogleChrome()) {
      // --profile-directory 是本机 Chrome 的概念:内置 Chromium 不传它,Edge 与 Firefox 也没有这一项
      info.set("profileDirectory", browser.selectedProfile == null ? ChromeBrowser.profileDirectory()
          : browser.selectedProfile.profileDirectory());
      info.set("userDataDir", browser.profileDir.toAbsolutePath().toString());
      if (browser.selectedProfile != null) {
        info.set("profile", browser.selectedProfile.name());
      }
    }
    if (browser.executable != null) {
      info.set("executable", browser.executable.toAbsolutePath().toString());
    }
    if (browser.profileNote != null) {
      info.set("note", browser.profileNote);
    }
    // 「这份 profile 里有没有登录态」:engineHonored:true 回答不了这件事,但它决定了要不要重新登录
    if (browser.profileSeenBefore != null) {
      info.set("profileSeenBefore", browser.profileSeenBefore);
    }
    if (browser.previousProfileEngine != null) {
      info.set("previousEngine", browser.previousProfileEngine);
      info.set("previousBrowser", browser.previousProfileBrowser);
    }
    String loginNote = profileLoginNote(browser);
    if (loginNote != null) {
      info.set("profileNote", loginNote);
    }
    // 这次任务的调用追踪日志落在哪、暂存上传目录在哪:客户端-服务器模式下用户要知道去哪清理敏感数据
    info.set("trace", Kv.by("dir", CommandTraceLog.currentDir().toString())
        .set("enabled", Boolean.parseBoolean(String.valueOf(
            ChromeBrowser.config(CommandTraceLog.KEY_ENABLED) == null ? "true"
                : ChromeBrowser.config(CommandTraceLog.KEY_ENABLED))))
        .set("redact", CommandTraceLog.redactEnabled()));
    info.set("upload", Kv.by("dir", UploadStore.dir().toString()).set("enabled", UploadStore.enabled())
        .set("maxBytes", UploadStore.maxBytes()));
    return info;
  }

  /**
   * 当前活着的任务一览
   *
   * <p>
   * 以前「现在有哪些任务、各自停在哪一页、浏览器是不是还活着」只能靠翻日志猜。这个接口把
   * 进程内的实况直接列出来:每个任务一行(URL、标题、页签数、截图序号、在途请求),外加共享浏览器的
   * 类型与 profile 目录 —— 排查「孤儿浏览器占着 profile」「任务是不是没关干净」时先看它。
   */
  public RespBodyVo listTasks() {
    List<Kv> tasks = new ArrayList<>();
    for (BrowserInstance inst : INSTANCES.values()) {
      tasks.add(taskInfo(inst));
    }
    Kv data = Kv.by("count", tasks.size()).set("tasks", tasks);
    SharedBrowser browser = sharedBrowser;
    data.set("browser", browser == null ? null : describeBrowser(browser));
    // Side browsers, such as a headed window on a VNC display beside a headless browser.
    List<Kv> sides = new ArrayList<>();
    SIDE_BROWSERS.forEach((key, side) -> sides.add(describeBrowser(side).set("key", key)));
    data.set("sideBrowsers", sides);
    Kv launching = launchState;
    if (launching != null) {
      Long started = launching.getLong("startedAt");
      long startedAt = started == null ? System.currentTimeMillis() : started;
      data.set("launching", Kv.by("startedAt", startedAt).set("elapsedMs", System.currentTimeMillis() - startedAt)
          .set("browser", launching.get("browser")).set("headless", launching.get("headless"))
          .set("note", launching.get("note")))
          .set("note", "浏览器正在启动中,所以 count=0 是正常的(任务要等浏览器起来才注册):"
              + "现在这一步可能是在下载/升级 Playwright 的浏览器,先别重复 start;详情见 launching 字段");
    } else {
      data.set("launching", null);
    }
    return RespBodyVo.ok(data);
  }

  static Kv taskInfo(BrowserInstance inst) {
    // Health queries run outside the command lock. Never drive the shared
    // Playwright connection here, even for a seemingly harmless page.title().
    BrowserInstance.PageSnapshot snapshot = inst.currentSnapshot();
    Kv info = Kv.by("id", inst.id)
        .set("profileDir", inst.profileDir == null ? null : inst.profileDir.toAbsolutePath().toString())
        .set("tabCount", inst.pages.size()).set("captureSeq", inst.captureSeq.get())
        .set("url", snapshot.url()).set("title", snapshot.title()).set("pageSnapshot", true)
        .set("inflight", inst.inflight.get()).set("recorderAttachedAt", inst.recorderAttachedAt);
    SharedBrowser owner = inst.externalBrowser == null ? browserOf(inst) : null;
    if (owner != null) {
      info.set("headless", owner.headless).set("display", owner.display);
    }
    return info;
  }

  /**
   * 服务端运行时配置一览
   *
   * <p>
   * 「为什么这次不是我要的浏览器」「脚本目录在哪」「降级开关开着没」「日志落在哪」这类问题,
   * 以前只能靠翻配置文件加猜。这个接口把生效值一次列全:引擎/类型、解析后的 profile 目录、
   * 动作超时、两个降级开关、脚本目录、追踪与上传目录、以及当前任务数。
   *
   * @param browserId 可选:传了就顺带带上这个任务实际用的浏览器信息(与 start 回执里的 data.browser 同源)
   */
  public RespBodyVo getConfig(Long browserId) {
    Kv data = new Kv();
    data.set("workDir", Paths.get("").toAbsolutePath().normalize().toString());
    data.set("jsDir", scriptDir().toString());
    // 引擎与类型:engine 只分 chromium/firefox 两档,type 才是 auto/chromium/chrome/edge/firefox
    data.set("engine", BrowserEngine.current().id());
    data.set("configuredType", BrowserChoice.configured().id());
    data.set("typeChoices", BrowserChoice.CHOICES);
    // 托管 profile 目录**随浏览器类型而定**(本机 Chrome 走 CDP、固定一份 shared-default;内置 Chromium
    // 与 Firefox 走按端口派生那份),所以这里必须按「这次实际会落到的类型」解析 —— 直接报
    // managedProfileDir() 会在 browser=chrome 时给出一个浏览器根本不会用的目录,而 start 回执报的是另一个,
    // 排查「配置看着对、登录态却没了」时正好被它带偏。
    BrowserChoice effective = BrowserChoice.resolve(null);
    data.set("profileDir", Kv.by("resolved", effective.profileDir().toString())
        .set("forType", effective.id())
        .set("perPort", ChromeBrowser.perPortProfileDir())
        .set("configured", ChromeBrowser.config(ChromeBrowser.KEY_PROFILE_DIR))
        .set("cdpConfigured", ChromeBrowser.config(ChromeBrowser.KEY_CDP_PROFILE_DIR))
        .set("note", "resolved 就是这次真正会用的目录(与 start 回执的 data.browser.profileDir 同一个值)。"
            + "本机 Chrome 走 CDP,默认固定用 profiles/shared-default(browser.chrome.cdpProfileDir 可改);"
            + "内置 Chromium / Firefox 用 browser.profileDir,没显式配且 perPort 开着时按服务端口派生"
            + "(shared-<端口>)"));
    data.set("action", Kv.by("timeoutMs", actionTimeoutMs()).set("jsFallback", jsFallbackEnabled())
        .set("mouseFallback", mouseFallbackEnabled()));
    // 截图熔断与脚本/命令超时:这些是「出问题时最该看的四个数」,以前只在源码里,调用方完全看不到 ——
    // 实测出现过「截图一直没图,却不知道为什么、也不知道还能不能用 force 探一次」。
    int openCircuits = countOpenCaptureCircuits();
    data.set("capture", Kv.by("enabled", captureEnabled())
        .set("timeoutMs", captureTimeoutMs())
        .set("failThreshold", captureFailThreshold())
        .set("cooldownMs", captureCooldownMs())
        .set("spuriousCooldownMs", captureSpuriousCooldownMs())
        // 熔断是**每个任务**的状态,这里聚合成一个「现在有没有谁正瞎着」的信号:
        // 调用方(插件/CLI)拿它做健康检查时,不必再逐个任务去翻回执
        .set("circuitsOpen", openCircuits)
        .set("degraded", openCircuits > 0)
        .set("note", "自动截图连续失败 failThreshold 次后冷却 cooldownMs;伪故障单独计数、只冷却 "
            + "spuriousCooldownMs。冷却到期后会半开重试并清零计数。"
            + "circuitsOpen/degraded 是**此刻**有多少个任务的截图正被熔断。"
            + "手动 screenshot 传 force=true 可绕过冷却探测一次(失败不延长冷却)。"));
    data.set("eval", Kv.by("timeoutMs", evalTimeoutMs(null)).set("key", KEY_EVAL_TIMEOUT)
        .set("note", "execute_js 的单次预算,页内 Promise.race 兜底;单次调用可用 params.timeoutMs 覆盖,0 = 不限制。"
            + "page.evaluate 自身的 30 秒默认超时在 awaitPromise 上不生效,所以必须有这一层。"));
    data.set("command", Kv.by("timeoutMs", commandTimeoutMs()).set("hardTimeoutMs", commandHardTimeoutMs())
        .set("maxStuck", commandMaxStuck())
        .set("key", KEY_COMMAND_TIMEOUT)
        .set("note", "命令级 wall-clock 兜底:普通命令用 timeoutMs,\"本来就设计成要等\"的命令"
            + "(批次/等待/OCR/人机协同)用 hardTimeoutMs;同时最多允许 maxStuck 条命令卡住。0 = 关闭。"));
    data.set("network", Kv.by("record", networkRecordMode()).set("key", KEY_NETWORK_RECORD)
        .set("modes", new ArrayList<>(java.util.List.of("on", "lazy", "off")))
        .set("note", "on(默认)= 认领页签就挂请求/响应监听器,get_requests 一族能回看整个任务;"
            + "lazy = 第一次要读网络数据时才挂(挂之前的请求不会出现,见回执 recordedSince);"
            + "off = 永不挂,回执会明说「没在记」。这一族监听器是实测里最贵的伪故障来源"
            + "(response@/request@ 对象已释放),踩到时用 off 能彻底消掉它;"
            + "start 时可用 networkRecording 按任务覆盖(true=on / false=off)。"));
    data.set("launchTimeoutMs", launchTimeoutMs());
    data.set("trace", Kv.by("dir", CommandTraceLog.currentDir().toString())
        .set("enabled", Boolean.parseBoolean(String.valueOf(ChromeBrowser.config(CommandTraceLog.KEY_ENABLED) == null
            ? "true" : ChromeBrowser.config(CommandTraceLog.KEY_ENABLED))))
        .set("redact", CommandTraceLog.redactEnabled()));
    data.set("upload", Kv.by("dir", UploadStore.dir().toString()).set("enabled", UploadStore.enabled())
        .set("maxBytes", UploadStore.maxBytes()));
    // 读取与识图:这两处最容易"配了没生效" —— 一个是默认上限,一个是 OCR 走哪条路,
    // 所以直接把**生效值**报出来(而不是只报配置项的名字)
    data.set("extract", Kv.by("maxChars", defaultExtractMaxChars()).set("key", MAX_CHARS_KEY)
        .set("note", "extract_structured_data 与 extract_markdown 的默认上限;单次调用可用 maxChars 覆盖"));
    data.set("ocr", Kv.by("engine", OcrEngine.engineId()).set("describe", OcrEngine.describe())
        .set("command", OcrEngine.commandTemplate()).set("timeoutMs", OcrEngine.timeoutMs())
        .set("windowsAvailable", WindowsOcr.available())
        .set("note", "ocr_image 走哪条路。engine=windows 用系统 OCR(短文本/验证码);"
            + "engine=command 时由 " + OcrEngine.KEY_COMMAND + " 指定的外部文档 OCR 工具读数 —— "
            + "整页扫描件、票据、表格截图这类「图就是数据」的场景用后者"));
    data.set("tasks", INSTANCES.size());
    data.set("commands", CommandTableNamesHolder.names());
    data.set("java", System.getProperty("java.version"));
    Package playwrightPackage = Playwright.class.getPackage();
    data.set("playwright", playwrightPackage == null ? null : playwrightPackage.getImplementationVersion());
    if (browserId != null) {
      data.set("browser", browserInfo(browserId));
    }
    return RespBodyVo.ok(data);
  }

  /** 命令名清单(避免 service 直接依赖 CommandTable 造成的循环引用歧义) */
  private static final class CommandTableNamesHolder {
    private static java.util.Set<String> names() {
      return nexus.io.ai.browser.actions.registry.CommandTable.names();
    }

    private CommandTableNamesHolder() {
    }
  }

  /**
   * 主动关停:把所有任务与共享浏览器关掉
   *
   * <p>
   * 与直接杀进程的区别:这里会先关任务页签、再关共享浏览器、最后关 Playwright driver,浏览器进程
   * 能正常退出,不会留下占着 profile 目录的孤儿;也不会留下 {@code .startup-incomplete} 标记。
   * 服务进程本身不退出(HTTP 还能应答),要退出进程请用操作系统的停机方式。
   */
  public RespBodyVo shutdown() {
    List<Long> closed = new ArrayList<>();
    for (Long id : new ArrayList<>(INSTANCES.keySet())) {
      try {
        close(id);
        closed.add(id);
      } catch (RuntimeException e) {
        log.warn("关停任务 {} 失败:{}", id, briefMessage(e.getMessage()));
      }
    }
    closeSharedBrowser();
    for (SharedBrowser side : new ArrayList<>(SIDE_BROWSERS.values())) {
      closeBrowser(side);
    }
    return RespBodyVo.ok(Kv.by("closedTasks", closed).set("remainingTasks", INSTANCES.size()));
  }

  /**
   * 启动参数(Chromium 系:内置 Chromium、本机 Chrome、本机 Edge 共用这一套)
   *
   * @param executable  这次要用的可执行文件;null 表示交给 Playwright 自己解析(开发态的内置 Chromium)
   * @param userProfile 用用户自己的 Chrome 用户数据目录时才需要子 profile
   * @param type        浏览器类型:只有「本机 Chrome」才按它自己的身份出现,内置 Chromium 要伪装 UA,
   *                    Edge 则必须保留它自己的 UA(见下)
   */
  private static LaunchPersistentContextOptions buildOptions(boolean headless, Path executable, boolean userProfile,
      BrowserChoice type) {
    LaunchPersistentContextOptions opts = new BrowserType.LaunchPersistentContextOptions().setHeadless(headless);
    opts.setTimeout(launchTimeoutMs());

    opts.setIgnoreDefaultArgs(Lists.of("--enable-automation"));

    Dimension window = windowSize();
    // 在这里就解析视口策略:配置写错时要在**拉起浏览器之前**失败,而不是先开出一个窗口再报错
    BrowserViewport.Policy viewport = BrowserViewport.policy(headless);

    // 覆写/追加启动参数
    List<String> args = chromiumArgs(type);
    if (userProfile) {
      // 用户数据目录里可能有多个子 profile(Default / Profile 1 / ...),指定用哪一个
      args.addAll(ChromeBrowser.profileArgs());
    }
    if (type.isEdge()) {
      // Edge 自己的参数(默认没有;调用方可以用 browser.edge.extraArgs 补)
      args.addAll(EdgeBrowser.extraArgs());
    } else {
      // 调用方自己补的参数(语言、代理、--disable-extensions 之类)
      args.addAll(ChromeBrowser.extraArgs());
    }
    if (viewport.followsWindow()) {
      // 视口交给窗口时 Playwright 不会替我们定窗口大小(它的 --window-size 是跟着视口一起给的),
      // 不给的话窗口会用 profile 里上次留下的尺寸,或者 Chrome 自己的默认值 —— 那就不可预期了
      args.add("--window-size=" + window.width + "," + window.height);
    }
    opts.setArgs(args);

    // Chromium 沙箱:见 chromiumSandbox 的说明(这条路径走管道,Edge 走不了这里)
    opts.setChromiumSandbox(chromiumSandbox(type, true));

    // 可执行文件:本机 Chrome / Edge / 发行包内嵌的 Chromium;都没有时交给 Playwright 自己解析
    // (开发态会用它自己下载的浏览器)
    if (executable != null) {
      opts.setExecutablePath(executable);
      log.info("浏览器可执行文件:{}", executable);
    }

    // 下载
    opts.setAcceptDownloads(true);
    opts.setDownloadsPath(downloadsDir());

    // 视窗 & 设备仿真(设置哪些项由视口策略决定,见 applyViewport)
    applyViewport(opts, viewport);

    // 权限 & HTTP 头
    opts.setPermissions(Arrays.asList("clipboard-read", "clipboard-write", "notifications"));

    if (type == BrowserChoice.CHROMIUM) {
      // 内置/Playwright 自带的 Chromium 版本与真实 Chrome 不一致,统一伪装成 Windows 上的 Chrome;
      // 本机 Chrome 与 Edge 直接用自己的 UA —— 尤其 Edge:改掉的话 UA 里就没有 Edg/ 了,
      // 「这次到底用的哪个浏览器」在站点侧也就看不出来了
      opts.setUserAgent(BrowserUserAgent.CHROME_127_WIN_10);
    }
    opts.setServiceWorkers(ServiceWorkerPolicy.ALLOW);

    return opts;
  }

  /**
   * Firefox 的启动参数
   *
   * <p>
   * 与 Chromium 那份的差别不是「少抄了几行」,而是**这些选项在 Firefox 下根本不存在**:
   * <ul>
   * <li>{@code ignoreDefaultArgs} 里的 {@code --enable-automation} 是 Chromium 的启动标志;</li>
   * <li>{@code chromiumSandbox} 只对 Chromium 生效(Playwright 会把 {@code chromiumSandbox} 传给它,
   * Firefox 会报「选项不被支持」);</li>
   * <li>{@code serviceWorkers} 策略也是 Chromium 特有;</li>
   * <li>UA 不能覆写成 Chrome:注释里说得很清楚,Firefox 的价值就在于它是 Firefox —— 覆写 UA 会让
   * 「用哪个引擎」这件事失去意义,而且 UA 与引擎行为不一致本身就是异常信号。这里直接用 Firefox
   * 自己的 UA。</li>
   * </ul>
   *
   * <p>
   * 保留的是两边通用的部分:持久化上下文、下载、视口、设备仿真、权限(见
   * {@link BrowserEngine#firefoxPermissions()})与 {@code userPrefs}(见
   * {@link BrowserEngine#firefoxUserPrefs()})。
   */
  private static LaunchPersistentContextOptions buildFirefoxOptions(boolean headless, Path executable) {
    LaunchPersistentContextOptions opts = new BrowserType.LaunchPersistentContextOptions().setHeadless(headless);
    opts.setTimeout(launchTimeoutMs());

    BrowserViewport.Policy viewport = BrowserViewport.policy(headless);
    opts.setArgs(BrowserEngine.firefoxExtraArgs());
    opts.setFirefoxUserPrefs(BrowserEngine.firefoxUserPrefs());

    if (executable != null) {
      opts.setExecutablePath(executable);
      log.info("Firefox 可执行文件:{}", executable);
    }

    opts.setAcceptDownloads(true);
    opts.setDownloadsPath(downloadsDir());

    // 视口策略与 Chromium 一致(见 applyViewport)。这边**不额外给窗口尺寸参数**:
    // Playwright 给 Firefox 传的是 -width/-height,自己再补一组会多出一份互相冲突的参数,而这份 Firefox
    // 是 Playwright 自带的 juggler 构建、本机装不上(见类注释),不方便实测 —— 猜参数不如不猜。
    // 结果是 Firefox 的窗口用它自己的默认尺寸,视口跟随这个窗口。
    applyViewport(opts, viewport);

    opts.setPermissions(BrowserEngine.firefoxPermissions());

    return opts;
  }

  /**
   * 浏览器窗口的外框尺寸:可用工作区宽度的 28/32,高度取满
   *
   * <p>
   * Chromium 与 Firefox 共用同一套算法(见 {@link BrowserViewport#windowSize()}),免得两个引擎的窗口大小
   * 不一致(排查时看到的页面布局也就不一致)。注意这里量的是<b>可用工作区</b>、不是整块屏幕:任务栏不算
   * 进可用高度,否则窗口底边会被任务栏压住,压住的那几十像素正好是页面底部。
   */
  static Dimension windowSize() {
    return BrowserViewport.windowSize();
  }

  /**
   * 把视口策略落到启动参数上
   *
   * <p>
   * {@code followsWindow} 时用 {@code noDefaultViewport}({@code setViewportSize((ViewportSize) null)} →
   * {@code Optional.empty()} → 协议里的 {@code noDefaultViewport:true}),页面从此按窗口的实际内容区排版、
   * 随窗口缩放回流;否则钉死一个尺寸。
   *
   * <p>
   * <b>为什么显式传 null 而不是「什么都不设」</b>:不设的话 Playwright 会套上它自己的默认视口
   * 1280x720,于是又变回「页面尺寸和窗口对不上」,只是数字换了一个 —— 这正是以前那个毛病的来源。
   *
   * <p>
   * <b>设备仿真这三项必须跟着视口一起决定,不能无条件设。</b>Playwright 在校验上下文参数时明确拒绝
   * 「{@code viewport} 为 null 却给了 {@code deviceScaleFactor} / {@code isMobile} / {@code hasTouch}」
   * 的组合,报的是
   * {@code "deviceScaleFactor" option is not supported with null "viewport"},启动直接失败
   * (实测踩过:全量测试里两个打真实站点的用例就是这么挂的)。所以它们只在视口钉死时给;跟随窗口时
   * 由真实窗口与系统决定 —— {@code devicePixelRatio} 用真实 DPI 比,比硬写 1.0 更接近用户所见。
   */
  static void applyViewport(LaunchPersistentContextOptions opts, BrowserViewport.Policy viewport) {
    if (viewport.followsWindow()) {
      // 这个 cast 不能省:setViewportSize 有 (int,int) 与 (ViewportSize) 两个重载,不写类型会挑不准
      opts.setViewportSize((ViewportSize) null);
      log.info("页面视口:跟随真实窗口(noDefaultViewport),窗口缩放时页面会跟着回流");
    } else {
      opts.setViewportSize(viewport.width, viewport.height);
      opts.setDeviceScaleFactor(1.0);
      opts.setIsMobile(false);
      opts.setHasTouch(false);
      log.info("页面视口:固定 {}x{}{}", viewport.width, viewport.height,
          viewport.note == null ? "" : "（" + viewport.note + "）");
    }
  }

  /**
   * 进程内共享的 Playwright(driver)
   *
   * <p>
   * {@code Playwright.create()} 会拉起一个 node driver 进程并完成握手,每次大约几百毫秒, 而且每个实例都常驻一个
   * node 进程。但服务里根本不需要多个 driver:浏览器本身就只有一份(见 {@link SharedBrowser}),一个 driver
   * 能同时管着它下面的所有上下文与页签。所以全进程共用一个 driver,{@code start} 只在这个共享浏览器上开一个
   * 页签。
   */
  private static Playwright playwright() {
    Playwright current = sharedPlaywright;
    if (current != null) {
      return current;
    }
    synchronized (PlaywrightService.class) {
      if (sharedPlaywright == null) {
        long startedAt = System.currentTimeMillis();
        PlaywrightDriverCompat.ensureWebViewCompatDriver();
        sharedPlaywright = Playwright.create();
        log.info("创建共享 Playwright(driver),耗时 {}ms", System.currentTimeMillis() - startedAt);
      }
      return sharedPlaywright;
    }
  }

  /**
   * 把共享的 Playwright 判死并关掉,下次 {@link #playwright()} 会重新创建
   *
   * <p>
   * 只在 driver 已经不可用时调用。传进来的实例可能已经半死,close() 本身也可能抛异常, 所以这里的失败只记 debug 日志。
   */
  private static void discardPlaywright() {
    synchronized (PlaywrightService.class) {
      Playwright dead = sharedPlaywright;
      sharedPlaywright = null;
      if (dead != null) {
        try {
          dead.close();
        } catch (RuntimeException e) {
          log.debug("关闭失效的 Playwright 失败:{}", e.getMessage());
        }
      }
    }
  }

  /**
   * 用共享的 Playwright 起一个持久化上下文(按引擎选 chromium / firefox)
   *
   * <p>
   * 第一次失败时把共享实例判死、重建一个再试一次:driver 进程可能已经被上一次任务带崩了, 重建比让用户去重启整个服务划算。第二次还失败就把异常抛出去。
   */
  private static BrowserContext launchContext(Path profileDir, LaunchPersistentContextOptions opts,
      BrowserEngine engine) {
    releaseStaleProfileLock(profileDir);
    String display = pendingDisplay.get();
    if (display != null) {
      // Playwright replaces the environment when one is given, so it must carry everything the browser inherits.
      Map<String, String> environment = new HashMap<>(System.getenv());
      environment.put("DISPLAY", display);
      opts.setEnv(environment);
    }
    try {
      return playwrightType(engine).launchPersistentContext(profileDir, opts);
    } catch (RuntimeException first) {
      log.warn("启动浏览器失败,重建共享 Playwright 后重试一次:{}", first.getMessage());
      discardPlaywright();
      releaseStaleProfileLock(profileDir);
      try {
        return playwrightType(engine).launchPersistentContext(profileDir, opts);
      } catch (RuntimeException second) {
        throw new IllegalStateException(launchFailureMessage(profileDir, engine, second), second);
      }
    }
  }

  /**
   * 清掉上一次「服务被强杀」留下的 profile 痕迹
   *
   * <p>
   * 实测坑:直接 kill 掉服务进程**不会**关掉它启动的浏览器(浏览器是独立进程,driver 死了它就变成孤儿),
   * 孤儿浏览器会一直占着 profile 目录。下次服务启动时,Firefox 的表现是<b>既不连管道也不退出</b>,
   * {@code start} 一直卡到启动超时 —— 排查时完全看不出是「上次没退干净」。
   *
   * <p>
   * 要清的是两个文件:
   * <ul>
   * <li>{@code parent.lock}:Firefox / Chromium 的「这个 profile 正在被使用」标记;</li>
   * <li>{@code .startup-incomplete}:Firefox 在启动开始时写下、启动完成时删掉。上一次启动没走完
   * (进程被强杀)它就留在那里,下一次启动会走「上次崩过」那条路,同样卡住。</li>
   * </ul>
   *
   * <p>
   * 判断「有没有活着的实例」只在 Windows 上做:Windows 不允许删除带字节范围锁的文件,所以
   * <b>parent.lock 删得掉就证明没有活着的持有者</b>(删不掉说明真有一个实例在用,那就什么都不动)。
   * POSIX 没有这个保证(删除成功也不代表没人在用),贸然删锁会让两个实例共用一个 profile 而损坏数据,
   * 所以非 Windows 一律不动。
   */
  private static void releaseStaleProfileLock(Path profileDir) {
    if (profileDir == null || !System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
      return;
    }
    Path lock = profileDir.resolve("parent.lock");
    Path startupMarker = profileDir.resolve(".startup-incomplete");
    if (Files.exists(lock)) {
      try {
        Files.delete(lock);
        log.info("清掉残留的 profile 锁(上一次服务被强杀后遗留):{}", lock);
      } catch (IOException e) {
        // 删不掉 = 真有一个活着的浏览器实例在用它,保持原样
        log.debug("profile 锁还在被占用,保留:{}", lock);
        return;
      }
    }
    if (Files.exists(startupMarker)) {
      try {
        Files.delete(startupMarker);
        log.info("清掉上一次没走完启动留下的标记(不清它,Firefox 下次启动会卡住):{}", startupMarker);
      } catch (IOException e) {
        log.debug("启动标记删不掉,保留:{}", startupMarker);
      }
    }
  }

  /**
   * 启动浏览器的超时(毫秒)
   *
   * <p>
   * Playwright 默认给 180 秒,而正常启动只要几秒。实测「profile 被残留进程占住」时它会**一直卡到超时**,
   * 180 秒的等待让排查变成「等三分钟才看到一句话」,所以默认收到 60 秒;慢机器上可以用
   * {@code browser.launch.timeoutMs} 调大。
   */
  private static double launchTimeoutMs() {
    String configured = ChromeBrowser.config(KEY_LAUNCH_TIMEOUT);
    if (configured != null) {
      try {
        double parsed = Double.parseDouble(configured.trim());
        if (parsed > 0) {
          return parsed;
        }
      } catch (NumberFormatException e) {
        log.warn("{} 不是合法数字,按默认值处理:{}", KEY_LAUNCH_TIMEOUT, configured);
      }
    }
    return DEFAULT_LAUNCH_TIMEOUT_MS;
  }

  /** 启动失败时把「最可能的原因」写进错误里,免得只看到一句 Timeout 180000ms exceeded */  private static String launchFailureMessage(Path profileDir, BrowserEngine engine, RuntimeException cause) {
    String message = cause.getMessage() == null ? cause.toString() : cause.getMessage();
    StringBuilder text = new StringBuilder("启动浏览器失败(").append(engine.id()).append(",profile=")
        .append(profileDir).append("):").append(message.replaceAll("\\s+", " ").trim());
    if (message.contains("Timeout")) {
      text.append("。常见原因:上一次服务是被强制结束的,它启动的浏览器进程还活着并占着这个 profile 目录")
          .append("(profile 里的 parent.lock)。先结束残留的浏览器进程")
          .append(engine.isFirefox() ? "(firefox.exe)" : "(chrome.exe / msedge.exe)")
          .append(",或换一个 browser.profileDir 再重试。");
    }
    return text.toString();
  }

  /** 引擎 → Playwright 的浏览器类型({@code playwright().chromium()} / {@code playwright().firefox()}) */
  private static com.microsoft.playwright.BrowserType playwrightType(BrowserEngine engine) {
    return engine.isFirefox() ? playwright().firefox() : playwright().chromium();
  }

  /**
   * 浏览器启动参数
   *
   * <p>
   * 这里**不传** {@code --no-sandbox} 与 {@code --disable-web-security}:Chrome 把这两个
   * 标志当成「不受支持的命令行标志」,启动时会打印
   * {@code You are using an unsupported command-line flag: --no-sandbox. Stability and security will suffer.}
   * 并在窗口上挂一条提示。
   *
   * <p>
   * 注意 {@code --no-sandbox} 不是这里加的,而是 Playwright 自己加的:它的
   * {@code chromiumSandbox} 默认就是 {@code false},见驱动的
   * {@code _innerDefaultArgs}:{@code if (options.chromiumSandbox !== true) chromeArguments.push("--no-sandbox")}。
   * 本项目默认**开启**沙箱(见 {@link #chromiumSandbox(BrowserChoice)}),所以那条警告条默认不会再出现;
   * 只有把 {@code browser.chromium.sandbox=false}(或者跑在 Linux / Edge 上)时才会有。
   */
  static List<String> chromiumArgs() {
    return chromiumArgs(BrowserChoice.AUTO);
  }

  /**
   * Chromium-family launch arguments for a specific browser choice.
   *
   * <p>
   * Both launch paths must go through this method: {@link #buildOptions} (Playwright's persistent
   * context) and {@link #cdpArgs} (our own process + remote debugging port). Adding a flag to only
   * one of them leaves the other path broken depending on which browser/profile is used.
   */
  static List<String> chromiumArgs(BrowserChoice type) {
    List<String> args = new ArrayList<>();
    // 不禁用 AutomationControlled：该启动参数会触发 Chromium 的不受支持标志提示。
    if (isLinux()) {
      // 容器里 /dev/shm 往往只有 64MB,不加这个 Chrome 会随机崩
      args.add("--disable-dev-shm-usage");
    }
    args.addAll(softwareWebglArgs(type));
    if (Boolean.TRUE.equals(pendingFakeMedia.get())) {
      args.addAll(FAKE_MEDIA_ARGS);
    }
    return args;
  }

  /**
   * Whether software WebGL (SwiftShader) is enabled for this launch.
   *
   * <p>
   * {@code browser.chromium.softwareWebgl} wins when set; otherwise Linux defaults to on and other
   * platforms to off. See {@link #KEY_SOFTWARE_WEBGL} for why Linux needs it.
   */
  static boolean softwareWebgl() {
    String configured = ChromeBrowser.config(KEY_SOFTWARE_WEBGL);
    if (configured != null) {
      return Boolean.parseBoolean(configured.trim());
    }
    return isLinux();
  }

  /**
   * Software WebGL flags for this launch, unless the caller already pinned a renderer.
   *
   * <p>
   * {@code browser.chrome.extraArgs} / {@code browser.edge.extraArgs} are the escape hatch: when
   * they contain {@code --use-angle}, {@code --use-gl} or {@code --enable-unsafe-swiftshader}, the
   * user has already decided how WebGL should be provided. Adding our defaults would at best
   * duplicate a flag and at worst conflict with it (Chromium keeps only one ANGLE backend), so we
   * leave the whole decision to that configuration.
   */
  static List<String> softwareWebglArgs(BrowserChoice type) {
    if (!softwareWebgl()) {
      return List.of();
    }
    List<String> userArgs = type == null ? ChromeBrowser.extraArgs() : type.extraArgs();
    if (hasWebglArg(userArgs)) {
      log.info("extraArgs 已显式指定 WebGL/GL 启动参数，跳过默认的 SwiftShader({})",
          String.join(" ", SOFTWARE_WEBGL_ARGS));
      return List.of();
    }
    return SOFTWARE_WEBGL_ARGS;
  }

  /** True when the user already supplied an ANGLE/GL or SwiftShader flag themselves. */
  static boolean hasWebglArg(List<String> args) {
    for (String arg : args) {
      if (arg == null) {
        continue;
      }
      String flag = arg.trim().toLowerCase(java.util.Locale.ROOT);
      if (flag.equals("--use-angle") || flag.startsWith("--use-angle=")
          || flag.equals("--use-gl") || flag.startsWith("--use-gl=")
          || flag.equals("--enable-unsafe-swiftshader") || flag.equals("--disable-unsafe-swiftshader")) {
        return true;
      }
    }
    return false;
  }

  /**
   * 是否开启 Chromium 沙箱
   *
   * <p>
   * 默认**开着**(Windows / macOS 这类普通桌面环境):本机 Chrome 与内置 Chromium 的进程沙箱都能正常
   * 工作,关掉它换不来任何东西,只换来窗口上那条
   * {@code You are using an unsupported command-line flag: --no-sandbox. Stability and security will suffer.}
   * 提示条和更差的隔离。开着之后 Playwright 不会再往命令行里塞 {@code --no-sandbox}
   * (见驱动的 {@code _innerDefaultArgs}:{@code if (options.chromiumSandbox !== true) chromeArguments.push("--no-sandbox")}),
   * CDP 那条路(自己拉 Chrome)也不会再加它 —— 两边都看这个开关,不会一半开一半关。
   *
   * <p>
   * Linux 上默认**关着**,与以前的版本一致:服务多数跑在容器里、以 root 运行,而 Chrome 以 root 启动时
   * 会直接报 {@code Running as root without --no-sandbox is not supported} 并退出。Linux 桌面(非 root、
   * 内核允许用户命名空间)想开就配 {@code browser.chromium.sandbox=true}。
   *
   * <p>
   * <b>Edge 默认也开着,但它必须走 CDP 那条路</b>(见 {@link #launchOverCdp}):实测
   * (Edge 145.0.3800.97 / Windows)开沙箱时,Playwright 的 {@code launchPersistentContext}
   * (用 {@code --remote-debugging-pipe})拉起来的 Edge 会启动即退出,报
   * {@code Target page, context or browser has been closed};把启动方式换成
   * {@code --remote-debugging-port} 就一切正常。也就是说问题在「沙箱 + 管道」这个组合,不在 Edge 或
   * 沙箱本身 —— 所以 {@code browser=edge} 走自己拉进程 + CDP,沙箱照样开着。下面这个
   * {@code overPipe} 参数就是为这件事留的:谁把 Edge 弄回管道启动,这里会自动把沙箱关掉(并打一条
   * 警告),而不是让浏览器起不来。
   *
   * <p>
   * 三种取值都用 {@code browser.chromium.sandbox} 覆盖:
   * <ul>
   * <li>{@code true}:始终开启(容器里以 root 跑时 Chrome 会起不来,见上;Edge 走管道时会被忽略);</li>
   * <li>{@code false}:始终关闭,回到以前那种「带提示条、没有沙箱」的跑法;</li>
   * <li>不配:按平台默认(非 Linux 开,Linux 关)。</li>
   * </ul>
   *
   * @param type    这次用的是哪个浏览器
   * @param overPipe 这次是不是用 Playwright 的 {@code launchPersistentContext}(管道)启动的
   */
  static boolean chromiumSandbox(BrowserChoice type, boolean overPipe) {
    boolean edgeOverPipe = overPipe && type != null && type.isEdge();
    String configured = ChromeBrowser.config(KEY_SANDBOX);
    if (configured != null) {
      boolean wanted = Boolean.parseBoolean(configured.trim());
      if (wanted && edgeOverPipe) {
        log.warn("browser.chromium.sandbox=true 与 Edge 的管道启动不兼容（实测 Edge 会启动即退出），"
            + "这次仍按关闭处理；用 browser=edge 时它走的是 CDP,沙箱是开着的");
      }
      return wanted && !edgeOverPipe;
    }
    if (edgeOverPipe) {
      return false;
    }
    return !isLinux();
  }

  /**
   * 用用户自己的 profile 时,我们自己拉 Chrome 用的启动参数
   *
   * <p>
   * 这条路径上没有 Playwright 帮忙兜底(它那些默认参数是配 {@code launchPersistentContext} 的),
   * 所以只挑真正需要的:不弹首启/默认浏览器询问、别拦弹窗(服务靠弹窗切页签)、后台页签不要被降频
   * (否则等待会莫名超时)、沙箱按 {@link #chromiumSandbox(BrowserChoice)} 的决定走(关着时这条路径得自己加
   * {@code --no-sandbox},Playwright 管不到它)。视口在 CDP 模式下没有 {@code setViewportSize} 的初始值,
   * 用 {@code --window-size} 给一个,页面级视口后续仍可用 {@code set_viewport} 调整。
   *
   * @param type 这次拉起来的是哪个浏览器:只影响沙箱这一个开关
   */
  static List<String> cdpArgs(boolean headless, BrowserChoice type) {
    List<String> args = new ArrayList<>(chromiumArgs(type));
    // 默认 0 = 让浏览器自己挑端口(空闲端口一定在 10000 以上),端口号从它的 stderr
    // ("DevTools listening on ws://...")里读。刻意不用 9222:那是别的工具的约定俗成端口,不是
    // Chrome 的默认值,跟着用只会互相抢(见 ChromeBrowser.KEY_CDP_PORT 的说明)。
    args.add("--remote-debugging-port=" + cdpDebugPort());
    args.add("--no-first-run");
    args.add("--no-default-browser-check");
    args.add("--disable-search-engine-choice-screen");
    args.add("--disable-breakpad");
    // 点击 target=_blank / window.open 会开新页签,不能让弹窗拦截把这条路掐了
    args.add("--disable-popup-blocking");
    args.add("--disable-prompt-on-repost");
    args.add("--disable-hang-monitor");
    args.add("--disable-background-timer-throttling");
    args.add("--disable-renderer-backgrounding");
    args.add("--disable-backgrounding-occluded-windows");
    args.add("--metrics-recording-only");
    args.add("--force-color-profile=srgb");
    if (!chromiumSandbox(type, false)) {
      // 这条路径不经过 Playwright,chromiumSandbox=false 不会自动变成 --no-sandbox,得自己加
      args.add("--no-sandbox");
    }
    Dimension window = BrowserViewport.windowSize();
    args.add("--window-size=" + window.width + "," + window.height);
    if (headless) {
      args.add("--headless=new");
      args.add("--hide-scrollbars");
      args.add("--mute-audio");
    }
    return args;
  }

  /**
   * 这次给 Chrome 的调试端口:{@code browser.chrome.debugPort} 配了就用它,否则 0(自动挑)
   *
   * <p>
   * 非数字、小于等于 0、或大于 65535 都按 0 处理 —— 配错了就当没配,而不是让 Chrome 因为一个非法端口
   * 起不来。0 的语义是「让 Chrome 自己挑一个空闲端口」,挑出来的端口一定在 10000 以上。
   */
  static int cdpDebugPort() {
    String configured = ChromeBrowser.config(ChromeBrowser.KEY_CDP_PORT);
    if (configured == null || configured.isBlank()) {
      return 0;
    }
    try {
      int port = Integer.parseInt(configured.trim());
      return port <= 0 || port > 65535 ? 0 : port;
    } catch (NumberFormatException e) {
      log.warn("{} 不是合法端口,按 0(自动挑)处理:{}", ChromeBrowser.KEY_CDP_PORT, configured);
      return 0;
    }
  }

  /** 当前系统是不是 Linux:命令行标志与路径差异都靠它判断 */
  static boolean isLinux() {
    String os = EnvUtils.get("os.name", "");
    return os.toLowerCase().contains("linux");
  }

  private static String userHome() {
    return EnvUtils.get("user.home", ".");
  }

  private static <T> void listen(BrowserInstance inst, Page page, Consumer<Consumer<T>> add,
      Consumer<Consumer<T>> remove, Consumer<T> handler) {
    Consumer<T> activeHandler = event -> {
      if (!inst.detached) {
        handler.accept(event);
      }
    };
    add.accept(activeHandler);
    inst.listenerCleanup.computeIfAbsent(page, ignored -> new ArrayList<>()).add(() -> remove.accept(activeHandler));
  }

  private static void detachTaskPage(BrowserInstance inst, Page page) {
    List<Runnable> cleanup = inst.listenerCleanup.remove(page);
    if (cleanup != null) {
      for (Runnable remove : cleanup) {
        try {
          remove.run();
        } catch (RuntimeException error) {
          log.warn("Failed to remove listener for task {}: {}", inst.id, error.getMessage());
        }
      }
    }
    if (!page.isClosed()) {
      for (String pattern : inst.routedPatterns) {
        page.unroute(pattern);
      }
    }
  }

  /** 弹窗、控制台日志、页面错误、弹窗页签:每个页签都要挂一次 */
  private void attachListeners(BrowserInstance inst, Page page) {
    inst.observePage(page, safeUrl(page), "");
    listen(inst, page, page::onFrameNavigated, page::offFrameNavigated, frame -> {
      if (frame.parentFrame() == null) {
        // Invalidate the previous document's title, including on same-URL reloads.
        inst.observePage(page, frame.url(), "");
      }
    });
    listen(inst, page, page::onDialog, page::offDialog, dialog -> {
      Kv info = Kv.by("type", dialog.type()).set("message", dialog.message()).set("defaultValue", dialog.defaultValue())
          .set("seq", inst.dialogSeq.incrementAndGet()).set("timestamp", System.currentTimeMillis());
      inst.lastDialog = info;
      log.info("弹窗:{} {}", info.getStr("type"), info.getStr("message"));
      if (inst.scriptDialogPages.contains(page)) { return; }
      if (inst.dismissDialogs) {
        dialog.dismiss();
      } else {
        dialog.accept();
      }
    });
    // 日志行尾部带 @tab <url片段>:多页签任务(弹窗同属一个任务)的日志混在一个列表里,
    // 没有来源标记就分不清哪条是谁打的(get_console_logs 的 tab 参数按这个标记过滤)
    listen(inst, page, page::onConsoleMessage, page::offConsoleMessage,
        msg -> addBounded(inst.consoleLogs, msg.type() + ": " + msg.text() + " @tab " + tabLabel(page)));
    listen(inst, page, page::onPageError, page::offPageError,
        error -> addBounded(inst.pageErrors, error + " @tab " + tabLabel(page)));
    // 下载刻意**不在这里注册 page.onDownload**:Playwright Java 的 Page 级事件在客户端是挂到
    // **上下文**上再按页过滤的,每个页签注册一次就会不断累积上下文级监听器;而上下文事件分发一旦碰到
    // 已经释放的对象就会抛 `Object doesn't exist: response@…`,并在**后续任意一次 API 调用**上重抛
    // (这一族异常在真实站点上会稳定复现:几条毫不相干的命令报同一个已释放的对象)。
    // 下载的判定改成纯服务端地数下载目录,见 countDownloadFiles —— 不碰 Playwright 对象,少一份分发面。
    // 这个页签弹出的新窗口归同一个任务,别人看不见
    listen(inst, page, page::onPopup, page::offPopup, popup -> { if (inst.externalBrowser == null) { inst.lastPopupAt = System.currentTimeMillis(); claimPage(inst, popup); } });
    // 页签被人工关掉(共用浏览器时很常见)后要有人接管「当前页」
    listen(inst, page, page::onClose, page::offClose, closed -> onPageClosed(inst, closed));
  }

  /**
   * 页签被关掉后的收尾
   *
   * <p>
   * 关掉的是任务当前页时,换成该任务还活着的页签;一个都不剩就补一个新页签,别让任务直接变成不可用
   * (共用用户 profile 时,人工在窗口里点掉一个页签是很常见的操作)。任务自己正在 close 时跳过。
   */
  private void onPageClosed(BrowserInstance inst, Page page) {
    inst.pages.remove(page);
    detachTaskPage(inst, page);
    if (inst.detached || inst.page != page) {
      return;
    }
    recoverCurrentPage(inst);
  }

  /** 当前页没了:换成任务里还活着的页签,一个都不剩就补一个新的 */
  private void recoverCurrentPage(BrowserInstance inst) {
    if (inst.externalBrowser != null) { return; }
    List<Page> live = pagesOf(inst);
    if (!live.isEmpty()) {
      inst.page = live.get(0);
      activate(inst.page);
      return;
    }
    try {
      Page fresh = inst.context.newPage();
      inst.page = fresh;
      claimPage(inst, fresh);
      log.info("任务 {} 已经没有可用页签,已补一个新页签", inst.id);
    } catch (PlaywrightException e) {
      log.warn("任务 {} 补页签失败(浏览器可能已经关闭):{}", inst.id, briefMessage(e.getMessage()));
    }
  }

  /** 浏览器把下载落到的目录(与 {@code setDownloadsPath} 保持一致) */
  static Path downloadsDir() {
    return Paths.get(userHome(), "Downloads", "broswer");
  }

  /**
   * 下载目录里当前有多少个文件(读不到时返回 -1 = 未知)
   *
   * <p>
   * 这是「确实发生了下载」的**纯服务端**判定,刻意不去注册 {@code page.onDownload}:Playwright Java 的
   * Page 级事件在客户端是挂到**上下文**上再按页过滤的,每个页签注册一次就会不断累积上下文级监听器,
   * 而上下文事件分发碰到已释放对象会抛 {@code Object doesn't exist: response@…} 并在后续任意一次
   * API 调用上重抛。数目录不碰任何 Playwright 对象,也就不会增加那方面的分发面。
   *
   * <p>
   * <b>说明</b>:这一族「已释放对象」异常是**既有**问题(与本次改动无关),所以换实现并不是「修好了它」,
   * 只是不去增加新的分发面。
   *
   * <p>
   * 局限:下载目录是全进程共用的,并发任务之间会互相看见,所以只把它当**正向线索**用,不作否定证据。
   * 读不到目录时返回 -1(未知)。
   */
  static int countDownloadFiles() {
    try {
      Path dir = downloadsDir();
      if (!Files.isDirectory(dir)) {
        return 0;
      }
      try (java.util.stream.Stream<Path> files = Files.list(dir)) {
        return (int) files.filter(Files::isRegularFile).count();
      }
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }

  /**
   * 记录网络请求,onResponse 时回填状态码;带请求体的记下 postData,便于排查提交了什么
   *
   * <p>
   * 挂在**页签**上而不是上下文上:上下文是所有任务共用的,挂上下文会把别人的流量也记进这个任务的
   * {@code get_requests}。
   *
   * <p>
   * <b>默认不再是「认领页签就挂」</b>:见 {@link #KEY_NETWORK_RECORD} —— 这四个监听器是实测里最贵的
   * 伪故障来源(上下文级事件分发碰到已释放对象就抛,砸在后续任意一次 API 调用上)。
   * 现在只有 {@code browser.network.record=on}、或有命令真的要读网络数据时才走到这里。
   */
  /**
   * 按需把网络记录器挂上(默认 {@code lazy} 模式的入口)
   *
   * <p>
   * 每个要读网络数据的命令进来先调它一次:第一次调用会把监听器挂到当前页签上,之后一直是
   * 「本来就挂着」的快速路径。之所以不在 {@code start}/{@code claimPage} 时就挂:那会让**每一次**
   * 任务都背上四个上下文级监听器,而绝大多数任务从不读网络数据 —— 代价却是最贵的那类伪故障。
   *
   * @return {@code true} = 现在开始记了;{@code false} = 被 {@code browser.network.record=off} 关掉了,
   *         调用方应当如实说明「没在记」,而不是把空结果当成「没有请求」
   */
  boolean ensureRequestRecorder(BrowserInstance inst) {
    if ("off".equals(networkRecordModeFor(inst))) {
      return false;
    }
    if (!inst.recorderAttached) {
      Page page = inst.page;
      if (page == null) {
        return false;
      }
      attachRequestRecorder(inst, page);
    }
    return true;
  }

  /** 网络记录模式:**任务级覆盖**优先,否则用全局配置 */
  private static String networkRecordModeFor(BrowserInstance inst) {
    String override = inst == null ? null : inst.recorderMode;
    return override == null ? networkRecordMode() : override;
  }

  /** 网络记录被配置关掉时的统一说明:空结果必须能自证是「没在记」而不是「没有请求」 */
  private static Kv networkRecordingOffNote() {
    return Kv.by("networkRecorded", false).set("networkNote",
        "网络记录被 browser.network.record=off 关掉了：这个任务不记录请求/响应，"
            + "所以这里的空结果是「没在记」而不是「没有请求」。"
            + "需要读网络数据时把它改成 lazy 或 on，然后重新 start 一个任务。");
  }

  /** Requests keep finishing while a body is read, so one queue serves them all instead of one nested read each. */
  static void captureFinished(BrowserInstance inst, BrowserInstance.RecordedResponse recorded) {
    inst.captures.add(recorded);
    if (inst.capturing) {
      return;
    }
    inst.capturing = true;
    try {
      for (BrowserInstance.RecordedResponse next; (next = inst.captures.poll()) != null;) {
        ResponseBodyCache.capture(next);
      }
    } finally {
      inst.capturing = false;
    }
  }

  private void attachRequestRecorder(BrowserInstance inst, Page page) {
    inst.recorderAttachedAt = System.currentTimeMillis();
    inst.recorderAttached = true;
    listen(inst, page, page::onRequest, page::offRequest, request -> safely("onRequest", () -> {
      Kv entry = requestInfo(request);
      addBoundedRequest(inst.requests, entry);
      if (request != null) {
        rememberRequestIndex(inst, request, entry);
        inst.inflight.incrementAndGet();
      }
    }));
    listen(inst, page, page::onResponse, page::offResponse, response -> safely("onResponse", () -> {
      if (response != null) {
        recordResponse(inst, response);
      }
    }));
    // body 已下载完再读取,并留在当前 Playwright 调用线程上。
    // 在独立线程里 response.text() 会并发驱动同一个 Connection,打乱事件顺序。
    listen(inst, page, page::onRequestFinished, page::offRequestFinished, request -> safely("onRequestFinished", () -> {
      for (BrowserInstance.RecordedResponse recorded : snapshotResponses(inst)) {
        if (recorded.response.request() == request) {
          captureFinished(inst, recorded);
          break;
        }
      }
    }));
    listen(inst, page, page::onRequestFailed, page::offRequestFailed, request -> safely("onRequestFailed", () -> {
      if (request == null) {
        return;
      }
      Kv entry = inst.requestIndex.remove(request);
      if (entry != null) {
        entry.set("failure", request.failure()).set("finishedAt", System.currentTimeMillis());
        inst.inflight.decrementAndGet();
      }
    }));
  }

  /** 按 Playwright Connection 中的请求对象精确关联,不能按 URL 猜测并发请求的归属。 */
  static BrowserInstance.RecordedResponse recordResponse(BrowserInstance inst, Response response) {
    Request request = response.request();
    for (BrowserInstance.RecordedResponse recorded : snapshotResponses(inst)) {
      if (recorded.response == response || (request != null && recorded.response.request() == request)) {
        return recorded;
      }
    }
    Kv entry = request == null ? null : inst.requestIndex.remove(request);
    if (entry == null) {
      // 例如认领页签之前发出的请求。明示关联缺失,不能假装关联成功或串到同 URL 的请求。
      entry = requestInfo(request).set("correlationMissed", true).set("correlatedBy", "none");
      addBoundedRequest(inst.requests, entry);
    } else {
      entry.set("correlationMissed", false).set("correlatedBy", "identity");
      inst.inflight.decrementAndGet();
    }
    entry.set("status", response.status()).set("respondedAt", System.currentTimeMillis());
    return rememberResponse(inst, response, entry);
  }

  /**
   * 观测类钩子的安全边界:异常只记日志,绝不外抛
   *
   * <p>
   * 监听器里抛出的异常会被 Playwright 带到**后续 API 调用**上重新抛出,表现成「脚本明明已经跑完了,
   * 命令却报失败、返回值还丢了」(实测踩过:一条 20 秒的 execute_js 结果全丢,白重跑一遍流程)。
   * 记录/观测永远不该决定命令成败,所以这里一律兜住。
   */
  private static void safely(String hook, Runnable body) {
    try {
      body.run();
    } catch (Throwable t) {
      String message = briefMessage(String.valueOf(t.getMessage()));
      String key = hook + "|" + message;
      if (WARNED.size() < 200 && WARNED.add(key)) {
        log.warn("网络记录钩子 {} 异常,已忽略(不影响命令结果):{}", hook, message);
      } else {
        log.debug("网络记录钩子 {} 异常,已忽略:{}", hook, message);
      }
    }
  }

  /** 同一类钩子异常只告警一次,避免每来一个请求刷一行日志 */
  private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

  /**
   * 把任务已经注册过的路由规则补挂到新页签上
   *
   * <p>
   * 路由挂在页签上(而不是共用的上下文上),所以弹窗、new_tab 出来的新页签要自己补一遍,
   * 否则「只在这个任务里 mock 接口」会莫名其妙失效。
   */
  private static void applyRoutes(BrowserInstance inst, Page page) {
    for (String urlPattern : inst.routedPatterns) {
      registerRoute(inst, page, urlPattern);
    }
  }

  public static void fulfillRoute(Route route, int status, String body, String contentType, Map<String,String> headers) {
    Route.FulfillOptions options = new Route.FulfillOptions().setStatus(status).setBody(body == null ? "" : body);
    if (contentType != null) { options.setContentType(contentType); }
    if (headers != null) { options.setHeaders(headers); }
    route.fulfill(options);
  }

  private static void registerRoute(BrowserInstance inst, Page page, String urlPattern) {
    page.route(urlPattern, route -> {
      Kv current = inst.routes.get(urlPattern);
      if (current == null || "resume".equals(current.getStr("action"))) {
        route.resume();
      } else if ("mock".equals(current.getStr("action"))) {
        fulfillRoute(route, current.getInt("status"), current.getStr("body"), current.getStr("contentType"), null);
      } else {
        route.abort();
      }
    });
  }

  private static Kv requestInfo(Request request) {
    Kv entry = Kv.by("requestId", String.valueOf(SnowflakeIdUtils.id())).set("requestedAt", System.currentTimeMillis())
        .set("status", null);
    if (request == null) {
      // 请求对象可能已被回收(响应回调里 response.request() 返回 null 就是这种情况),
      // 这里必须空指针安全:以前直接 request.method() 会抛出去,把整条命令判成失败
      return entry.set("method", null).set("url", null).set("resourceType", null).set("requestUnavailable", true);
    }
    try {
      entry.set("method", request.method()).set("url", request.url()).set("resourceType", request.resourceType());
    } catch (PlaywrightException e) {
      entry.set("requestInfoError", briefMessage(e.getMessage()));
      return entry;
    }
    String body = safePostData(request);
    if (body != null) {
      // 记下之前就掩掉请求体里的凭据(JSON / 表单里的 apiKey、password、token…):这份记录会原样
      // 出现在 get_requests、get_response_body 的 request 字段、--out 与追踪日志里,原文一旦进了
      // 记录就没有地方能再拦住它。postDataLength 仍是原文长度。
      String recorded = CredentialRedactor.redactBody(body);
      entry.set("postData", truncate(recorded, MAX_RECORDED_BODY_CHARS)).set("postDataLength", body.length())
          .set("postDataTruncated", recorded.length() > MAX_RECORDED_BODY_CHARS);
      if (recorded != body) {
        entry.set("postDataRedacted", true);
      }
    }
    return entry;
  }

  /**
   * 记入 requestIndex,并保证它**有界**。
   *
   * <p>
   * 条目本来只在「收到响应」或「请求失败」时删除。可请求完全可能两者都不发生(页面被杀、上下文被拆、
   * 监听器挂上之前就结束的请求),那些条目会一直留着,并且**握着 Playwright 的 Request 对象** ——
   * 任务活得越久涨得越多。超限时按迭代顺序丢掉一批最老的:丢掉的关联会在回执里体现为
   * {@code correlationMissed},而不是崩溃或错配(见 recordResponse 的关联规则)。
   */
  private static void rememberRequestIndex(BrowserInstance inst, Request request, Kv entry) {
    Map<Request, Kv> index = inst.requestIndex;
    synchronized (index) {
      int limit = Math.max(200, networkRequests() * 5);
      if (index.size() >= limit) {
        java.util.Iterator<Request> iterator = index.keySet().iterator();
        int drop = Math.max(1, limit / 10);
        while (iterator.hasNext() && drop > 0) {
          iterator.next();
          iterator.remove();
          drop--;
        }
      }
      index.put(request, entry);
    }
  }

  /** 请求体只在少数请求上有,取不到时不要影响记录本身 */
  private static String safePostData(Request request) {
    try {
      return request.postData();
    } catch (PlaywrightException e) {
      return null;
    }
  }

  /**
   * 保留最近 100 个响应(带时间戳),get_response_body / wait_for_response 靠它回捞响应体
   *
   * <p>
   * xhr/fetch 的 body 在 requestfinished 事件里抄一份:浏览器只会短暂保留响应体,不抄的话「保留 100 个响应」
   * 在真实页面上等于「都读不到」(见 {@link ResponseBodyCache})。
   */
  private static BrowserInstance.RecordedResponse rememberResponse(BrowserInstance inst, Response response, Kv request) {
    BrowserInstance.RecordedResponse recorded =
        new BrowserInstance.RecordedResponse(response, System.currentTimeMillis(), request);
    synchronized (inst.recentResponses) {
      inst.recentResponses.addLast(recorded);
      int keep = networkRecentResponses();
      while (inst.recentResponses.size() > keep) {
        inst.recentResponses.removeFirst();
      }
    }
    return recorded;
  }

  private static String truncate(String value, int max) {
    if (value == null) {
      return null;
    }
    return value.length() <= max ? value : value.substring(0, max) + "...(截断)";
  }

  private static void addBounded(List<String> list, String item) {
    String bounded = item != null && item.length() > MAX_LOG_LINE_CHARS
        ? item.substring(0, MAX_LOG_LINE_CHARS) + "...[truncated " + (item.length() - MAX_LOG_LINE_CHARS) + " chars]"
        : item;
    synchronized (list) {
      if (list.size() >= 200) {
        list.remove(0);
      }
      list.add(bounded);
    }
  }

  /** Sites log whole payloads to the console; one such line must not dominate every later response. */
  private static final int MAX_LOG_LINE_CHARS = 4000;

  /**
   * 日志行的页签标签:取 url 最后一段路径(如 {@code rtcCall}),没有路径就用主机名
   *
   * <p>
   * 多页签任务的控制台日志混在一个列表里,没有来源标记就分不清哪条是谁打的
   * (get_console_logs 的 tab 参数按这个标记过滤,跨页签流程不用再 switch_tab 之后再查)。
   */
  private static String tabLabel(Page page) {
    String url = safeUrl(page);
    if (url == null || url.isBlank()) {
      return "unknown";
    }
    // 去掉 query/hash 后取最后一段非空路径;整个路径都没有(根路径)就退回主机名
    String path = url.split("[?#]", 2)[0];
    String[] segments = path.split("/");
    for (int i = segments.length - 1; i >= 0; i--) {
      if (!segments[i].isBlank()) {
        return segments[i];
      }
    }
    try {
      return new java.net.URI(url).getHost() != null ? new java.net.URI(url).getHost() : "unknown";
    } catch (java.net.URISyntaxException e) {
      return "unknown";
    }
  }

  private static void addBoundedRequest(List<Kv> list, Kv item) {
    synchronized (list) {
      if (list.size() >= networkRequests()) {
        list.remove(0);
      }
      list.add(item);
    }
  }

  /**
   * 取出任务实例,并把命令体跑在它上面。
   *
   * <p>
   * 「取实例 + 判空返回」这三行原来在 {@code PlaywrightService} 里抄了上百遍。它的问题不是啰嗦,
   * 而是**抄漏一次**:少了判空就是对 null 解引用,少了返回就会继续往下跑到别处报一个不相干的错。
   * 收敛成一处之后,「取不到实例怎么办」只有一个答案。
   *
   * @param body 拿到实例后要执行的命令体
   * @return 命令体的回执
   */
  private static RespBodyVo withInstance(Long browserId,
      java.util.function.Function<BrowserInstance, RespBodyVo> body) {
    BrowserInstance inst = INSTANCES.get(browserId);
    if (inst == null) {
      return notFound(browserId);
    }
    return body.apply(inst);
  }

  /**
   * 同上,但取不到实例时回一条**自定义**消息。
   *
   * <p>
   * 少数命令的 not-found 文案要带上下文(例如提醒调用方先用 {@code tasks} 看有哪些 id),
   * 这时用这个重载;其余一律用上面那个 —— 默认文案只有一个版本,才不会各处说法不一。
   */
  private static RespBodyVo withInstance(Long browserId, String notFoundMessage,
      java.util.function.Function<BrowserInstance, RespBodyVo> body) {
    BrowserInstance inst = INSTANCES.get(browserId);
    if (inst == null) {
      return taskNotFound(notFoundMessage);
    }
    return body.apply(inst);
  }

  public BrowserInstance getInstance(long id) {
    return INSTANCES.get(id);

  }

  /** navigate 与 go_to_url 等价,返回 data.status */
  public RespBodyVo navigate(Long browserId, String url) {
    return goToUrl(browserId, url);
  }

  /**
   * 取浏览器当前状态:页签信息 + 页面结构化文本(可交互元素索引)
   *
   * <p>
   * 执行 buildDomTree 把当前页面转成 AI 可读的结构化文本,并缓存本次快照。返回的 text 每行 形如
   * {@code [index]<tag attr='value'>文本/>},其中 index 就是 click_element_by_index、
   * input_text、upload_file、get_dropdown_options、select_dropdown_option 要用的元素索引。
   * 页面变化后需要重新调用。
   *
   * <p>
   * 同时会做两件落盘动作(都放在 {@code data/&lt;id&gt;/} 下,由 /data/** 静态路由对外提供):
   * <ol>
   * <li>截一张图,文件名是自增序号 {@code &lt;seq&gt;.png}</li>
   * <li>把页签文本 + 可交互结构化文本写成同名 {@code &lt;seq&gt;.txt}</li>
   * </ol>
   * 返回的 data.seq / data.screenshot / data.state_file 就是这一对文件。
   *
   * @param browserId         任务 ID
   * @param highlight         是否在页面上绘制高亮框,默认 true
   * @param viewportExpansion 视口外扩像素,默认 0
   */
  public RespBodyVo getBrowserState(Long browserId, Boolean highlight, Integer viewportExpansion) {
    return getBrowserState(browserId, highlight, viewportExpansion, null, null);
  }

  /**
   * 同上,额外控制「可交互元素清单」的返回
   *
   * @param includeElements 是否在回执里内联 {@code data.elements}(索引 + 标签 + 文本 + 是否可见 +
   *                        盒子),默认 true。索引型命令要用的 index 就在这里,内联之后不必再单独调一次
   *                        {@code get_interactive_map}
   * @param maxElements     内联条数上限,默认 200(超出时回执带 {@code elementsTruncated=true},
   *                        完整清单仍可用 {@code get_interactive_map} 取)
   */
  public RespBodyVo getBrowserState(Long browserId, Boolean highlight, Integer viewportExpansion,
      Boolean includeElements, Integer maxElements) {
    return getBrowserState(browserId, highlight, viewportExpansion, includeElements, maxElements, null);
  }

  /**
   * 同上,额外控制「要不要连跨域 iframe 里的元素一起纳入快照」
   *
   * <p>
   * <b>为什么要有 {@code includeFrames}</b>:实测企业微信后台把「邮件」应用套在 {@code exmail.qq.com} 的
   * 跨域 iframe 里(微盘 / 文档 / 会议同理),顶层 {@code document} 里一个元素都没有 —— 常规手段全部失效。
   * 而 Playwright 本身能跨 frame(走浏览器协议,不依赖往页面里注入 JS),缺的只是把 {@code page.frames()}
   * 暴露出来。传 {@code includeFrames:true} 之后:
   *
   * <ul>
   * <li>每个 frame 的元素都进**同一个索引空间**,索引全局唯一,每项带 {@code frameIndex};</li>
   * <li>{@code data.text} 里用 {@code --- frame[i] <url> elements=N index=a..b ---} 标出边界;</li>
   * <li>按索引命令(click_element_by_index / input_text / …)**自动路由**到索引所在的 frame,调用方不必
   * 再传 frame 参数 —— 索引里已经带了 frame 信息。</li>
   * </ul>
   *
   * <p>
   * 默认 {@code false},行为与以前完全一致(只看顶层文档):带 frame 要多跑几轮脚本,而且绝大多数页面没有
   * 跨域 iframe,不该让所有调用方都付这个代价。
   *
   * @param includeFrames 是否把跨域 iframe 里的元素也纳入快照,默认 {@code false}
   */
  public RespBodyVo getBrowserState(Long browserId, Boolean highlight, Integer viewportExpansion,
      Boolean includeElements, Integer maxElements, Boolean includeFrames) {
    return getBrowserState(browserId, highlight, viewportExpansion, includeElements, maxElements,
        includeFrames, null);
  }

  /**
   * 同上,额外控制「用哪一种判据认定这份索引已经不能再用」
   *
   * <p>
   * <b>为什么要有 {@code strictSnapshot}</b>:默认判据是**逐元素重校验**(读到的每个索引按它的 xpath 再查一次,
   * 比对标签与 id/name,对不上才作废),页面里跟索引无关的变动 —— 实时价格每 5 秒刷新一次文字、状态灯换一个
   * class —— 都不再让整份索引失效。实测在实时行情页上,旧的「只要 DOM 变过就作废」判据会把索引**永久**判死:
   * 页面永远在变,于是每一次按索引点击都只能拿到「当前没有页面快照」,只能全程退回选择器与文本定位。
   *
   * <p>
   * 传 {@code true} 恢复旧的严格判据(读取期间只要发生任何 DOM 变更就作废),用于「宁可重取快照也不接受
   * 任何可能过期」的排查场景。两种判据下文档/URL/readyState/frame 读取失败这类问题都会照常作废索引。
   *
   * @param strictSnapshot 是否用旧的「任何 DOM 变更即作废」判据,默认 {@code false}
   */
  public RespBodyVo getBrowserState(Long browserId, Boolean highlight, Integer viewportExpansion,
      Boolean includeElements, Integer maxElements, Boolean includeFrames, Boolean strictSnapshot) {
    return getBrowserState(browserId, highlight, viewportExpansion, includeElements, maxElements,
        includeFrames, strictSnapshot, null);
  }

  public RespBodyVo getBrowserState(Long browserId, Boolean highlight, Integer viewportExpansion,
      Boolean includeElements, Integer maxElements, Boolean includeFrames, Boolean strictSnapshot, Boolean screenshot) {
    return getBrowserStateAttempt(browserId, highlight, viewportExpansion, includeElements, maxElements,
        includeFrames, Boolean.TRUE.equals(strictSnapshot), screenshot, 1);
  }

  private RespBodyVo getBrowserStateAttempt(Long browserId, Boolean highlight, Integer viewportExpansion,
      Boolean includeElements, Integer maxElements, Boolean includeFrames, boolean strictSnapshot, Boolean screenshot, int attempt) {
    return withInstance(browserId, inst -> {
      boolean doHighlight = Boolean.TRUE.equals(highlight);
      int expansion = viewportExpansion == null ? 0 : viewportExpansion;
      boolean withFrames = Boolean.TRUE.equals(includeFrames);

      Kv startStamp = snapshotStamp(inst);
      DOMState state;
      try {
        // 一律走「按 frame 逐个求值」这条路:同源 iframe 的元素仍然全部在快照里(和以前顺着 iframe 递归
        // 的结果一致),但每个索引现在都记着它属于哪个 frame,按索引命令**自动路由**到正确的文档 ——
        // 以前同源 iframe 里的元素拿不到正确路由(它们的 xpath 相对 iframe 文档,在主文档里求值必然失败)。
        // includeFrames 控制的是「要不要连跨域 iframe 也纳入」。
        state = DomService.getFrameState(inst.page, doHighlight, expansion, !withFrames);
      } catch (RuntimeException e) {
        inst.domState = null;
        inst.snapshotInvalidated = true;
        String raw = e.getMessage();
        // 只读快照撞上「页面正在导航」时必须能被归成可重试的 PAGE_NAVIGATING。以前这里只接
        // PlaywrightException,于是 frame 为 null 的 NPE 直接冒到 ActionService 的兜底分支,变成
        // ACTION_UNCERTAIN(「别重试」)。实测在控制台重定向循环里,同一条命令还会抛
        // Index 0 out of bounds for length 0 —— 一样是这里兜住,至少给出准确的方向。
        String prefix = ActionError.isPageNavigating(raw) ? ActionError.PAGE_NAVIGATING + " " : "";
        return RespBodyVo.fail(prefix + "构建页面结构失败：" + briefMessage(raw));
      }
      recordSnapshot(inst, state);

      Kv kv = Kv.by("url", inst.page.url());
      String text = frameText(state);
      // 页签只取一次:标题/URL 在这条回执里要用到三处(browser_state 文本、data.title、data.tabs),
      // 而每个 page.title() 都是一次 CDP 往返。
      List<TabInfo> infos = tabInfos(inst);
      String browserState = browserStateText(infos);
      TabInfo current = currentTab(infos);
      kv.set("title", current == null ? "" : current.title());
      // 给模型读的页签块,格式见 browserStateText
      kv.set("browser_state", browserState);
      kv.set("text", text);
      kv.set("tabs", tabs(infos));
      kv.set("pixels_above", state.getPixelsAbove());
      kv.set("pixels_below", state.getPixelsBelow());
      kv.set("viewport_height", state.getViewportHeight());
      kv.set("page_height", state.getPageHeight());
      // 供 diff_dom_text 比较"这一次快照和上一次差在哪"
      inst.lastDomText = text;

      if (withFrames) {
        kv.set("frames", frameList(state));
        kv.set("frameCount", state.getFrames().size());
        kv.set("includeFrames", true);
      } else {
        // 顶层看不到元素时主动提一句:这类站点的下一步不是「换个选择器」,而是 includeFrames / list_frames
        String hint = frameHint(inst, state);
        if (hint != null) {
          kv.set("frameHint", hint);
        }
      }

      // 页面上的大图:公告、票据、表格经常整块就是一张图,innerText 里一个字都读不到。主动提示一句,
      // 免得调用方反复换选择器去找一个"根本不在 DOM 文字里"的内容(实测政府公告的关键数据就是这样藏的)。
      Kv media = mediaHint(inst.page);
      if (media != null) {
        kv.set(media);
      }
      Kv challenge = detectBotChallenge(inst.page, isHeadless(inst));
      if (challenge != null) {
        kv.set("challenge", challenge);
      }

      // 索引清单:text 是给人读的树,index 才是按索引命令要用的东西,直接内联免得再跑一趟。
      // 这一步同时也是「索引还指不指得到当初那个元素」的校验依据,所以**不管调用方要不要内联清单都要跑** ——
      // 否则 includeElements:false 就等于跳过了校验,索引再也没人检查。
      List<Kv> allElements = interactiveElements(inst);
      if (includeElements == null || includeElements) {
        int cap = maxElements == null || maxElements <= 0 ? DEFAULT_MAX_INLINE_ELEMENTS : maxElements;
        List<Kv> all = allElements;
        List<Kv> inline = all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all;
        // elementsTruncated 无论是否截断都要给:调用方靠它判断「清单是不是全的」,缺字段会让人以为没截断
        kv.set("elements", inline).set("elementCount", all.size()).set("elementsTruncated", all.size() > cap);
        if (all.size() > cap) {
          kv.set("elementsHint", "元素清单已截断到 " + cap + " 条,完整清单用 get_interactive_map");
        }
      }

      // 截图 + 同名的可交互结构化文本
      Kv capture = capture(inst, screenshot == null ? captureEnabled() : screenshot);
      kv.set(capture);
      String stateFile = writeStateFile(inst, capture.getInt("seq"), browserState, text);
      if (stateFile != null) {
        kv.set("state_file", stateFile);
      }
      Kv endStamp = snapshotStamp(inst);
      List<String> issues = snapshotIssues(startStamp, endStamp, state, allElements, strictSnapshot);
      kv.set("snapshotConsistent", issues.isEmpty()).set("snapshotAttempts", attempt);
      kv.set("pageAppearsBlank", text.isBlank());
      // 读取期间页面动过没有,以及动的是「结构」还是「内容」,都要报出来:判据靠它作废索引,
      // 默认判据下它也是「为什么这次没作废」的依据,排查时不用再猜。
      // 报**这一次读取期间的增量**,不是页面累计值 —— 累计值一路只增不减,放在回执里没法回答
      // 「刚才读的时候页面在动吗」这个唯一要紧的问题。
      kv.set("snapshotMutations", mutationDelta(startStamp, endStamp, "mutations"))
          .set("snapshotStructuralMutations", mutationDelta(startStamp, endStamp, "structuralMutations"))
          .set("snapshotContentMutations", mutationDelta(startStamp, endStamp, "contentMutations"))
          .set("snapshotStrict", strictSnapshot);
      if (!issues.isEmpty()) {
        // Never leave indices from a known mixed snapshot available to later actions.
        inst.domState = null;
        inst.snapshotInvalidated = true;
        if (attempt < 2) {
          return getBrowserStateAttempt(browserId, highlight, viewportExpansion, includeElements,
              maxElements, includeFrames, strictSnapshot, screenshot, attempt + 1);
        }
        kv.set("snapshotIssues", issues).set("indicesUsable", false)
            .set("snapshotLastMutation", endStamp.get("lastMutation"))
            .set("snapshotHint", "页面在读取期间变化或部分读取失败；本次索引已作废，请等待目标内容后重新读取快照。");
      } else {
        kv.set("indicesUsable", true).set("snapshotVersion", inst.snapshotVersion.get());
        // 默认判据下页面完全可能「动过但索引仍然有效」(实时行情、时钟、状态灯)。不说明一句的话,
        // 调用方看到 snapshotMutations 不为 0 会以为索引不可信,又白跑一遍重取快照。
        boolean contentChanged = !java.util.Objects.equals(
            startStamp.get("contentMutations"), endStamp.get("contentMutations"));
        if (contentChanged) {
          kv.set("snapshotNote", "读取期间页面有 " + mutationDelta(startStamp, endStamp, "contentMutations")
              + " 次内容变动(文字/属性),未增删元素、且索引指向的元素逐个重校验通过,索引仍可用。");
        }
      }
      return RespBodyVo.ok(kv);
    });
  }

  /**
   * 页面上有没有"大图"
   *
   * <p>
   * 判据是**渲染面积**而不是原始尺寸:{@code 宽 ≥ 120 且 高 ≥ 120 且面积 ≥ 4 万像素}。
   * 阈值这样定是因为两边都会踩:
   * <ul>
   * <li>只看"两边都 ≥ 200"会漏掉**宽而扁**的内容图 —— 实测一份表格截图是 240×180,真内容却被判成图标;</li>
   * <li>只看面积会捞进 1200×90 的装饰横幅 —— 高度那一档把它挡掉。</li>
   * </ul>
   * 没有大图时返回 {@code null}(回执里干脆不出现这个字段,免得每条回执都多一段噪声)。
   *
   * <p>
   * 这条提示的价值在**换方向**:调用方发现 {@code innerText} 里没有要找的数字时,第一反应是换选择器、
   * 换 frame、重取快照 —— 而真相常常是"那些字根本不在 DOM 里,它们是一张图的像素"。实测一份政府公告的
   * 建设用地明细表就是如此:整页文字里找不到一个面积数字,数字全在附件图里。
   */
  private static Kv mediaHint(Page page) {
    try {
      Object raw = page.evaluate("() => {"
          + " const imgs = Array.from(document.querySelectorAll('img'));"
          + " const big = imgs.filter(im => { const w = im.naturalWidth || 0, h = im.naturalHeight || 0;"
          + "   return w >= 120 && h >= 120 && w * h >= 40000; });"
          + " return { total: imgs.length, big: big.length,"
          + "   samples: big.slice(0, 3).map(im => ({ src: (im.currentSrc || im.src || '').slice(0, 160),"
          + "     w: im.naturalWidth || 0, h: im.naturalHeight || 0 })) }; }");
      if (!(raw instanceof java.util.Map)) {
        return null;
      }
      java.util.Map<?, ?> map = (java.util.Map<?, ?>) raw;
      int big = map.get("big") instanceof Number ? ((Number) map.get("big")).intValue() : 0;
      if (big <= 0) {
        return null;
      }
      Kv kv = Kv.by("mediaCount", map.get("big")).set("imageCount", map.get("total"))
          .set("mediaHint", "这一页有 " + big + " 张大图（宽高都不小于 120、面积不小于 4 万像素）。公告扫描件、票据、"
              + "表格截图这类内容**不在 DOM 文字里**，innerText/extract_structured_data 读不到 —— 用 download_image "
              + "取原始文件，再交给 ocr_image 识别；只要看这一块长什么样就用 get_element_screenshot");
      if (map.get("samples") instanceof List && !((List<?>) map.get("samples")).isEmpty()) {
        kv.set("mediaSamples", map.get("samples"));
      }
      return kv;
    } catch (RuntimeException e) {
      // 提示性字段,读不到就算了:绝不能因为它把一次成功的快照变成失败
      log.debug("统计页面大图失败:{}", briefMessage(e.getMessage()));
      return null;
    }
  }

  /** 某类变更计数在这一次读取期间的增量(两个时间点都没读到就按 0) */
  static int mutationDelta(Kv before, Kv after, String field) {
    Object from = before.get(field);
    Object to = after.get(field);
    if (!(from instanceof Number) || !(to instanceof Number)) {
      return 0;
    }
    return ((Number) to).intValue() - ((Number) from).intValue();
  }

  /**
   * Observe document identity and DOM mutations, excluding our own highlight overlay.
   *
   * <p>
   * 变更分两类计数 —— <b>结构类</b>(childList 里增删了元素节点,会挪动同级位置、从而挪动位置型 xpath)与
   * <b>内容类</b>(文字节点改写、属性变化)。索引能不能继续用,靠的是「按 xpath 逐个重校验」,不是这个计数;
   * 分开计数只是为了在回执里说清「页面到底动的是结构还是内容」,以及给 {@code strictSnapshot} 提供判据。
   */
  private static Kv snapshotStamp(BrowserInstance inst) {
    try {
      Object raw = inst.page.evaluate("""
          () => {
            const key = '__dsbSnapshotWatch';
            if (!window[key] || window[key].document !== document) {
              const watch = {document, id: performance.timeOrigin + ':' + Math.random(), count: 0,
                structural: 0, content: 0};
              watch.observer = new MutationObserver(records => {
                for (const r of records) {
                  const e = r.target.nodeType === 1 ? r.target : r.target.parentElement;
                  if (e?.closest('#playwright-highlight-container')) continue;
                  // Playwright screenshots temporarily hide input carets via inline style.
                  // Ignore only caret-color/no-op changes; visibility/layout styles still count.
                  if (r.type === 'attributes' && r.attributeName === 'style') {
                    const normalized = value => {
                      const style = document.createElement('span').style;
                      style.cssText = value || '';
                      style.removeProperty('caret-color');
                      return style.cssText;
                    };
                    if (normalized(r.oldValue) === normalized(e?.getAttribute('style'))) continue;
                  }
                  if (r.type === 'childList' && [...r.addedNodes, ...r.removedNodes].length &&
                      [...r.addedNodes, ...r.removedNodes].every(n =>
                        n.nodeType === 1 && n.id === 'playwright-highlight-container')) continue;
                  watch.count++;
                  // 只有「增删了元素节点」才会挪动同级序号,进而挪动位置型 xpath;纯文字改写不会。
                  if (r.type === 'childList' &&
                      [...r.addedNodes, ...r.removedNodes].some(n => n.nodeType === 1)) {
                    watch.structural++;
                  } else {
                    watch.content++;
                  }
                  watch.lastMutation = {type:r.type, tag:e?.tagName, attribute:r.attributeName};
                }
              });
              watch.observer.observe(document, {subtree:true, childList:true, attributes:true,
                attributeOldValue:true, characterData:true});
              window[key] = watch;
            }
            const w = window[key];
            return {documentId:w.id, mutations:w.count,
              structuralMutations:w.structural, contentMutations:w.content,
              lastMutation:w.lastMutation,
              url:location.href, readyState:document.readyState};
          }
          """);
      return new Kv().set((Map<?, ?>) raw);
    } catch (RuntimeException e) {
      return Kv.by("error", briefMessage(e.getMessage()));
    }
  }

  static List<String> snapshotIssues(Kv before, Kv after, DOMState state, List<Kv> elements) {
    return snapshotIssues(before, after, state, elements, false);
  }

  /**
   * 这份快照能不能继续用来按索引操作
   *
   * <p>
   * <b>判据为什么从「DOM 变更计数」细化为「结构变更 + 逐元素重校验」</b>:索引解析成的是<b>位置型 xpath</b>
   * (形如 {@code html/body/div[2]/form/input[1]},只有同级序号、没有 class 谓词),所以「页面变了多少次」
   * 跟「索引还指不指得到原来那个元素」不是一回事:
   *
   * <ul>
   * <li><b>内容类变动</b>(价格文字刷新、状态灯换 class、style 微调)不会挪动任何同级序号,位置型 xpath 照样
   * 指回同一个元素。旧的判据却把整个文档的任何一次这类变动都算作「快照不可信」,在实时行情页上直接退化成
   * <b>永久失效</b> —— 那儿的价格每几秒刷新一次,于是每一次按索引点击都只能拿到「当前没有页面快照」,
   * 只能全程改用选择器与文本定位。</li>
   * <li><b>结构类变动</b>(增删元素)会挪动同级序号,索引区间确实不再可信,照旧一律作废。</li>
   * </ul>
   *
   * <p>
   * 除此之外还做一次**逐元素重校验**:读到的每个索引按它的 xpath 再查一次(这一步 {@code get_browser_state}
   * 本来就在做,结果落在元素的 {@code resolved} 字段上),再比对标签与 id/name,对不上就作废。这比单看
   * 变更计数更强 —— 计数没变但某个 xpath 已经指向别的元素时,旧判据反而发现不了。
   *
   * @param strict true 时退回旧判据(任何 DOM 变更,含纯内容变动,一律作废),见 {@code getBrowserState}
   *               的 strictSnapshot
   */
  static List<String> snapshotIssues(Kv before, Kv after, DOMState state, List<Kv> elements, boolean strict) {
    List<String> issues = new ArrayList<>();
    if (before.containsKey("error") || after.containsKey("error")) issues.add("document_probe_failed");
    for (String field : List.of("documentId", "url")) {
      if (!java.util.Objects.equals(before.get(field), after.get(field))) issues.add(field + "_changed");
    }
    // 变更计数分两类看:
    // - 结构类(读取期间增删了元素节点):位置型 xpath 的序号会整体挪位,索引区间不再可信 → 一律作废;
    // - 内容类(文字改写、class/style 等属性变化):不会挪位,默认模式下不再因此作废索引,严格模式仍然作废。
    String mutationField = strict ? "mutations" : "structuralMutations";
    if (!java.util.Objects.equals(before.get(mutationField), after.get(mutationField))) {
      issues.add("mutations_changed");
    }
    if ("loading".equals(after.get("readyState"))) issues.add("document_loading");
    for (FrameSnapshot frame : state.getFrames()) {
      if (!frame.skipped && frame.readFailure != null) issues.add("frame_read_failed:" + frame.index);
      if (frame.main && !java.util.Objects.equals(frame.url, after.get("url"))) issues.add("frame_url_changed");
    }
    if (elements != null) {
      boolean unresolved = false;
      List<String> moved = new ArrayList<>();
      for (Kv element : elements) {
        if (Boolean.FALSE.equals(element.get("resolved"))) {
          unresolved = true;
          continue;
        }
        // 重读回来的标签/id/name 与快照里记的不一致 → 这个位置已经不是当初那个元素了。
        // 只比这三样(不比文本、不比 class):它们是身份,不是会持续变动的内容。
        if (!identityMatches(element)) {
          Object index = element.get("index");
          moved.add(String.valueOf(index));
        }
      }
      if (unresolved) issues.add("elements_unresolved");
      if (!moved.isEmpty()) issues.add("element_identity_changed:" + String.join(",", moved));
    }
    return issues;
  }

  /**
   * 快照记下的身份与重读回来的身份是否一致(tag 必比;id/name 只在两边都拿到时比)
   *
   * <p>{@code interactiveElements} 把重读结果平铺进了元素 Kv,所以 {@code tag} 是重读值、{@code id}/{@code name}
   * 同样是;快照侧的身份在 {@code snapshotTag}/{@code snapshotId}/{@code snapshotName} 上。
   */
  private static boolean identityMatches(Kv element) {
    Object readTag = element.get("tag");
    Object snapTag = element.get("snapshotTag");
    if (readTag != null && snapTag != null && !String.valueOf(readTag).equalsIgnoreCase(String.valueOf(snapTag))) {
      return false;
    }
    for (String field : List.of("id", "name")) {
      Object read = element.get(field);
      Object snap = element.get("snapshot" + Character.toUpperCase(field.charAt(0)) + field.substring(1));
      if (read != null && snap != null && !String.valueOf(read).equals(String.valueOf(snap))) {
        return false;
      }
    }
    return true;
  }

  /**
   * 带 frame 的快照文本:每段前面一行 {@code --- frame[i] ... ---}
   *
   * <p>
   * 分隔行是**必须的**:不带边界的话,模型无法判断某个 {@code [index]} 到底属于哪个文档,也就无法解释
   * 「为什么这个索引点下去没反应」。
   */
  static String frameText(DOMState state) {
    if (state == null || !state.hasFrames()) {
      return state == null || state.getElementTree() == null ? ""
          : state.getElementTree().clickableElementsToString(null);
    }
    List<FrameSnapshot> included = new ArrayList<>();
    for (FrameSnapshot frame : state.getFrames()) {
      if (!frame.skipped) {
        included.add(frame);
      }
    }
    // 只有一个 frame(绝大多数页面)时不加分隔行,文本与以前逐字节一致
    boolean withHeaders = included.size() > 1;
    StringBuilder sb = new StringBuilder();
    for (FrameSnapshot frame : included) {
      if (sb.length() > 0) {
        sb.append('\n');
      }
      if (withHeaders) {
        sb.append(frame.header()).append('\n');
      }
      if (frame.text != null && !frame.text.isEmpty()) {
        sb.append(frame.text).append('\n');
      }
    }
    return sb.toString().stripTrailing();
  }

  /** frame 清单(给 list_frames 与带 frame 的 get_browser_state 共用) */
  static List<Kv> frameList(DOMState state) {
    List<Kv> items = new ArrayList<>();
    if (state == null || !state.hasFrames()) {
      return items;
    }
    for (FrameSnapshot frame : state.getFrames()) {
      Kv item = Kv.by("index", frame.index).set("url", frame.url).set("name", frame.name)
          .set("isMain", frame.main).set("depth", frame.depth).set("elementCount", frame.elementCount);
      if (frame.parentIndex >= 0) {
        item.set("parentIndex", frame.parentIndex);
      }
      if (frame.hasElements()) {
        item.set("indexRange", frame.firstIndex + "-" + frame.lastIndex);
      }
      if (frame.readFailure != null) {
        item.set("readError", frame.readFailure);
      }
      if (frame.skipped) {
        item.set("skipped", true).set("skipReason", frame.skipReason);
      }
      items.add(item);
    }
    return items;
  }

  /**
   * 顶层一个元素都没读到、但页面上确实有 iframe 时,主动指出下一步
   *
   * <p>
   * 这类站点的症状很有迷惑性:{@code get_browser_state} 只回一个主站外壳,看起来像「页面还没加载完」或
   * 「选择器写错了」,于是反复重取快照。真实原因是内容在跨域 iframe 里,下一步应该是 {@code includeFrames}
   * 或 {@code list_frames},而不是重试。
   *
   * <p>顶层一个元素都没读到时说得更重一点 —— 那几乎肯定就是「内容全在 iframe 里」。
   */
  private static String frameHint(BrowserInstance inst, DOMState state) {
    int skipped = 0;
    if (state != null) {
      for (FrameSnapshot frame : state.getFrames()) {
        if (frame.skipped) {
          skipped++;
        }
      }
    }
    if (skipped == 0) {
      return null;
    }
    String next = "用 get_browser_state 传 includeFrames:true 一次拿到全部 frame 的元素"
        + "(索引全局唯一、自动路由),或先 list_frames 看有哪些 frame";
    if (state.getSelectorMap().isEmpty()) {
      return "顶层文档里没有可交互元素,而页面上还有 " + skipped + " 个跨域 iframe 没纳入本次快照:"
          + "内容很可能就在它们里面(企业微信的邮件/微盘/文档/会议都是这种形态)。" + next;
    }
    return "页面上还有 " + skipped + " 个跨域 iframe 没纳入本次快照,它们里面的元素这次读不到。" + next;
  }

  /**
   * 列出页面上所有 frame
   *
   * <p>
   * 顺序固定:主 frame 是 0,其余按 frame 树深度优先编号(自己从 {@code mainFrame()} 递归 {@code childFrames()}
   * 展开,不用顺序没有写进契约的 {@code page.frames()})。带上每个 frame 的可交互元素数与索引区间,便于判断
   * 「要读的内容在哪个 frame 里」。
   *
   * @param refresh 是否顺便重建一次带 frame 的快照(默认 true):没有快照时只回 URL/名称,拿不到元素数与
   *                索引区间,对定位帮助有限
   */
  public RespBodyVo listFrames(Long browserId, Boolean refresh) {
    return withInstance(browserId, inst -> {
      boolean rebuild = refresh == null || refresh;
      if (rebuild) {
        try {
          recordSnapshot(inst, DomService.getFrameState(inst.page, false, 0));
        } catch (PlaywrightException e) {
          return RespBodyVo.fail("list_frames 失败：读取页面 frame 失败（" + briefMessage(e.getMessage()) + "）");
        }
      }
      List<Kv> frames = frameList(inst.domState);
      if (frames.isEmpty()) {
        // 快照不是带 frame 的那种时,至少把 frame 的 URL/名称给出来,别让调用方以为「一个 frame 都没有」
        for (DomService.FrameNode node : DomService.frameTree(inst.page)) {
          Kv item = Kv.by("index", frames.size()).set("url", safeFrameUrl(node.frame))
              .set("name", safeFrameName(node.frame)).set("isMain", node.parentIndex < 0).set("depth", node.depth);
          if (node.parentIndex >= 0) {
            item.set("parentIndex", node.parentIndex);
          }
          frames.add(item);
        }
      }
      Kv data = Kv.by("count", frames.size()).set("frames", frames)
          .set("note", "index 0 是主 frame;跨域 iframe 也能读到 URL(这是识别它的主要依据)。"
              + "要读 iframe 里的元素用 get_browser_state 的 includeFrames:true");
      return RespBodyVo.ok(data);
    });
  }

  private static String safeFrameUrl(Frame frame) {
    try {
      String url = frame.url();
      return url == null ? "" : url;
    } catch (PlaywrightException e) {
      return "";
    }
  }

  private static String safeFrameName(Frame frame) {
    try {
      String name = frame.name();
      return name == null ? "" : name;
    } catch (PlaywrightException e) {
      return "";
    }
  }

  /**
   * 只重取一次快照,不落盘
   *
   * <p>
   * diff_dom_text 用:它每次都要重新 buildDomTree,但不需要产生一对新的截图/文本文件, 否则对比一次页面就多两张垃圾文件。
   */
  private RespBodyVo buildState(BrowserInstance inst, Boolean highlight, Integer viewportExpansion) {
    boolean doHighlight = Boolean.TRUE.equals(highlight);
    int expansion = viewportExpansion == null ? 0 : viewportExpansion;
    DOMState state;
    try {
      state = DomService.getClickableElements(inst.page, doHighlight, -1, expansion);
    } catch (PlaywrightException e) {
      return RespBodyVo.fail("构建页面结构失败：" + briefMessage(e.getMessage()));
    }
    recordSnapshot(inst, state);
    String text = state.getElementTree().clickableElementsToString(null);
    inst.lastDomText = text;
    List<TabInfo> infos = tabInfos(inst);
    TabInfo current = currentTab(infos);
    return RespBodyVo.ok(Kv.by("url", inst.page.url()).set("title", current == null ? "" : current.title())
        .set("browser_state", browserStateText(infos)).set("text", text).set("tabs", tabs(infos)));
  }

  /**
   * 页签信息文本块,给模型直接读
   *
   * <p>
   * 格式固定为(编号从 1 开始):
   *
   * <pre>
   * Browser tab: 1, Title: "哔哩哔哩 (゜-゜)つロ 干杯~-bilibili", URL: "https://www.bilibili.com/".
   * Browser tab: 2,
   * current tab is: 1
   * </pre>
   *
   * <p>
   * 标题和 URL 都取不到的页签(新建但还没加载完的空白页)只输出 {@code Browser tab: N, }。 注意这里的编号是 1 基,而
   * data.tabs 里的 index 与 switch_tab 的 pageIndex 仍然是 0 基。
   */
  public static String browserStateText(BrowserInstance inst) {
    return browserStateText(tabInfos(inst));
  }

  /**
   * 页签快照:每个页签的 title/url 只取一次。
   *
   * <p>
   * 以前同一次 {@code get_browser_state} 里,当前页签的标题会被取三次(browser_state 文本一次、
   * data.tabs 一次、data.title 再一次),其余页签取两次 —— 而 {@code page.title()} 每次都是一次
   * CDP 往返。要的本来是同一份数据,现在统一从这里取。
   */
  record TabInfo(int index, String title, String url, boolean current) {
  }

  static List<TabInfo> tabInfos(BrowserInstance inst) {
    List<Page> pages = pagesOf(inst);
    List<TabInfo> infos = new ArrayList<>(pages.size());
    for (int i = 0; i < pages.size(); i++) {
      Page page = pages.get(i);
      TabInfo tab = new TabInfo(i, safeTitle(page), safeUrl(page), page == inst.page);
      inst.observePage(page, tab.url(), tab.title());
      infos.add(tab);
    }
    return infos;
  }

  static TabInfo currentTab(List<TabInfo> infos) {
    for (TabInfo info : infos) {
      if (info.current()) {
        return info;
      }
    }
    return null;
  }

  static String browserStateText(List<TabInfo> infos) {
    StringBuilder sb = new StringBuilder();
    for (TabInfo info : infos) {
      String title = info.title();
      String url = info.url();
      sb.append("Browser tab: ").append(info.index() + 1).append(", ");
      if (title.isEmpty() && url.isEmpty()) {
        sb.append('\n');
        continue;
      }
      if (!title.isEmpty()) {
        sb.append("Title: \"").append(title).append('"');
      }
      if (!url.isEmpty()) {
        if (!title.isEmpty()) {
          sb.append(", ");
        }
        sb.append("URL: \"").append(url).append('"');
      }
      sb.append(".\n");
    }
    TabInfo current = currentTab(infos);
    sb.append("current tab is: ").append(current == null ? 0 : current.index() + 1);
    return sb.toString();
  }

  private static String safeUrl(Page page) {
    try {
      String url = page.url();
      return url == null ? "" : url;
    } catch (PlaywrightException e) {
      return "";
    }
  }

  /** 截图与结构化文本的落盘目录:data/&lt;id&gt;/ */
  public static Path dataDir(long taskId) {
    return Paths.get(DATA_DIR, String.valueOf(taskId));
  }

  /**
   * 运行期产物的保留天数(0 = 不清理,默认 0)
   *
   * <p>
   * <b>为什么要有个清理开关</b>:每次「可能改变页面」的命令都会落一张截图,实测一台机器上很快就是
   * {@code data/} 下 66 个任务目录 / 3167 张 PNG / 约 393 MB,而且**没有任何自动回收** ——
   * 平台的 {@code cleanup} 命令默认还是 dryRun,没人会记得去点。
   *
   * <p>
   * 默认仍然是 <b>0(不清理)</b>:截图与同名结构化文本是排查证据,自动删别人的证据比占点磁盘更糟。
   * 需要时把它设成天数(例如 7),{@code start} 时会顺带清理一次(每小时最多一次)。
   *
   * <p>
   * 只在本服务<b>自己生成的文件名</b>上生效(见 {@link #ARTIFACT_NAME}),用户手动放进
   * {@code data/<id>/} 的任何文件都不会被碰。
   */
  public static final String KEY_DATA_RETENTION_DAYS = "browser.data.retentionDays";

  /** 本服务在 data/&lt;id&gt;/ 下生成的文件名:&lt;seq&gt;.png（截图）、&lt;seq&gt;.txt（同刻结构化文本）、shot-&lt;n&gt;.png（手动截图） */
  private static final Pattern ARTIFACT_NAME = Pattern.compile("^(\\d+\\.(png|txt)|shot-\\d+\\.png)$");

  /** 运行期产物清理的节流:每小时最多扫一次 */
  private static final long PRUNE_INTERVAL_MS = 3_600_000L;
  private static final AtomicLong LAST_PRUNE_AT = new AtomicLong();

  static int dataRetentionDays() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_DATA_RETENTION_DAYS), 0);
    return configured <= 0 ? 0 : configured.intValue();
  }

  /**
   * 清掉超过保留期的截图与结构化文本
   *
   * <p>
   * 判据只有两条:①文件名是本服务生成的那三种;②最后修改时间早于保留期。**不递归删目录里别的文件**,
   * 也不删非空目录 —— 这一条是有意的:data/&lt;id&gt;/ 里可能有用户自己放进去的产物(pdf 导出、
   * 手工保存的图),按目录整删会把它们一起带走。
   *
   * @return 删掉的文件数;未开启或没到节流窗口时返回 0
   */
  static int pruneExpiredArtifacts() {
    int days = dataRetentionDays();
    if (days <= 0) {
      return 0;
    }
    long now = System.currentTimeMillis();
    long last = LAST_PRUNE_AT.get();
    if (now - last < PRUNE_INTERVAL_MS || !LAST_PRUNE_AT.compareAndSet(last, now)) {
      return 0;
    }
    long cutoff = now - days * 86_400_000L;
    int removed = 0;
    Path root = Paths.get(DATA_DIR);
    if (!Files.isDirectory(root)) {
      return 0;
    }
    try (java.util.stream.Stream<Path> dirs = Files.list(root)) {
      for (Path dir : dirs.filter(Files::isDirectory).toList()) {
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
          for (Path file : files.toList()) {
            String name = file.getFileName().toString();
            if (!ARTIFACT_NAME.matcher(name).matches()) {
              continue;
            }
            try {
              if (Files.getLastModifiedTime(file).toMillis() < cutoff) {
                Files.deleteIfExists(file);
                removed++;
              }
            } catch (IOException ignored) {
              // 删不掉(占用/权限)就跳过:清理失败不该让 start 出问题
            }
          }
        } catch (IOException ignored) {
          // 同上
        }
      }
    } catch (IOException ignored) {
      return removed;
    }
    if (removed > 0) {
      log.info("已清理 {} 个超过 {} 天的运行期产物(截图/结构化文本)", removed, days);
    }
    return removed;
  }

  /**
   * 给当前页面截图,序号自增
   *
   * <p>
   * 文件落在 {@code data/&lt;id&gt;/&lt;seq&gt;.png},返回值里的 screenshot 是可以直接 GET 的
   * URL({@code /data/&lt;id&gt;/&lt;seq&gt;.png})。截图使用与手动截图相同的超时及熔断策略，不额外等待页面加载。
   *
   * @return 含 seq / screenshot / screenshot_path 的 Kv;截图失败时含 screenshot_error
   */
  public Kv capture(BrowserInstance inst) {
    return capture(inst, captureEnabled());
  }

  private Kv capture(BrowserInstance inst, boolean requested) {
    int seq = inst.captureSeq.incrementAndGet();
    Kv data = Kv.by("seq", seq);
    if (!requested) {
      return data.set("screenshot_skipped", "not-requested");
    }
    Path png = dataDir(inst.id).resolve(seq + ".png");
    CapturePolicy.Result result = CapturePolicy.run(inst, "viewport", false, false, null,
        (mode, timeout) -> withHighlightHidden(inst, () -> inst.page.screenshot(new Page.ScreenshotOptions().setTimeout(timeout))));
    data.set(result.data());
    // Automatic evidence failure must not replace the parent action's business error code.
    data.remove("errorCode");
    describeCapture(inst, data, result.ok());
    // Retain the historical distinction: an open circuit is skipped, not a new screenshot error.
    if (!result.ok()) {
      if ("circuit-open".equals(((Kv) data.get("capture")).get("stage"))) data.remove("screenshot_error");
      return data;
    }
    try {
      Files.createDirectories(png.getParent());
      Files.write(png, result.bytes());
      data.set("screenshot", "/" + DATA_DIR + "/" + inst.id + "/" + seq + ".png")
          .set("screenshot_path", png.toAbsolutePath().toString());
    } catch (IOException error) {
      data.set("screenshot_error", "截图写文件失败: " + error.getMessage());
      ((Kv) data.get("capture")).set("stage", "write-file");
    }
    return data;
  }

  static void describeCapture(BrowserInstance inst, Kv data, boolean captured) {
    Kv capture = (Kv) data.get("capture");
    if (capture == null) {
      return;
    }
    try {
      capture.set("pageClosed", inst.page.isClosed());
      ViewportSize viewport = inst.page.viewportSize();
      if (viewport != null) {
        capture.set("viewport", Kv.by("width", viewport.width).set("height", viewport.height));
      }
      if (inst.context != null && inst.context.browser() != null) {
        capture.set("browserConnected", inst.context.browser().isConnected());
      }
    } catch (RuntimeException ignored) {
      capture.set("connectionState", "unknown");
    }
    // Do not probe a failed capture or extend its circuit/timeout path.
    if (!captured) {
      return;
    }
    capture.set("observation", Kv.by("available", false));
    try {
      JSHandle handle = inst.page.waitForFunction("""
          () => ({available:true, observedAt:new Date().toISOString(),
            viewport:{width:innerWidth,height:innerHeight}, devicePixelRatio,
            visibilityState:document.visibilityState,
            visualViewport:window.visualViewport ? {width:visualViewport.width,
              height:visualViewport.height,scale:visualViewport.scale} : null})
          """, null, new Page.WaitForFunctionOptions().setPollingInterval(50).setTimeout(250));
      try {
        capture.set("observation", handle.jsonValue());
      } finally {
        handle.dispose();
      }
    } catch (RuntimeException ignored) {
      // A screenshot remains usable when a best-effort viewport observation is unavailable.
    }
  }

  private static RespBodyVo captureFailure(Kv data) {
    RespBodyVo result = RespBodyVo.fail("screenshot 失败：" + (data.get("screenshot_error") == null ? "截图熔断中" : data.get("screenshot_error")));
    result.setData(data);
    return result;
  }

  /**
   * 截图期间临时隐藏 get_browser_state 画的高亮层
   *
   * <p>
   * 高亮层({@code #playwright-highlight-container})是给智能体「看索引」用的覆盖层,但它会**被截进图里**。
   * 实测在 DeepSeek 平台的收银台上:微信支付二维码是 160×160 的 canvas,高亮层正好压在它上面,
   * 截出来的二维码是彩色的(橙 {@code 255,165,0} / 钢蓝 {@code 70,130,180} / 绯红 {@code 220,20,60}),
   * 人拿手机怎么都扫不出来;而图本身"有内容",只读文本完全发现不了这件事 —— 只有把图交给人才会暴露。
   *
   * <p>
   * 所以这里在截图前把高亮层 {@code display:none}、截完还原,一次修掉「截验证码 / 二维码 / 图表 / 纯图片按钮」
   * 这一整类场景。{@code extract_structured_data} 早就是这么干的(读正文前隐藏高亮层),这里是同一套做法。
   *
   * <p>
   * 隐藏失败不阻断截图:量不到高亮层(页面正在导航、容器还没画)时照常截,总比一张图都拿不到强。
   */
  private static <T> T withHighlightHidden(BrowserInstance inst, java.util.function.Supplier<T> action) {
    boolean hidden = false;
    try {
      hidden = Boolean.TRUE.equals(inst.page.evaluate(HIDE_HIGHLIGHT));
    } catch (PlaywrightException e) {
      log.debug("隐藏高亮层失败(照常截图):{}", briefMessage(e.getMessage()));
    }
    try {
      return action.get();
    } finally {
      if (hidden) {
        try {
          inst.page.evaluate(SHOW_HIGHLIGHT);
        } catch (PlaywrightException e) {
          log.debug("还原高亮层失败:{}", briefMessage(e.getMessage()));
        }
      }
    }
  }

  /** 隐藏高亮层:返回值表示「确实隐藏了」,截图后要按它决定是否还原 */
  private static final String HIDE_HIGHLIGHT =
      "() => { const c = document.getElementById('playwright-highlight-container');"
          + " if (!c) return false; c.style.display = 'none'; return true; }";

  /** 还原高亮层:置空 display 而不是写死一个值,免得覆盖页面自己设过的样式 */
  private static final String SHOW_HIGHLIGHT =
      "() => { const c = document.getElementById('playwright-highlight-container');"
          + " if (c) c.style.display = ''; }";

  /** 自动截图单次超时(毫秒,{@code browser.capture.timeoutMs}) */
  static double captureTimeoutMs() {
    return positiveDouble(ChromeBrowser.config(KEY_CAPTURE_TIMEOUT), DEFAULT_CAPTURE_TIMEOUT_MS);
  }

  /** 连续失败几次熔断({@code browser.capture.failThreshold}) */
  static int captureFailThreshold() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_CAPTURE_FAIL_THRESHOLD), 0);
    return configured <= 0 ? DEFAULT_CAPTURE_FAIL_THRESHOLD : configured.intValue();
  }

  /** 熔断时长(毫秒,{@code browser.capture.cooldownMs}) */
  static long captureCooldownMs() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_CAPTURE_COOLDOWN), 0);
    return configured <= 0 ? DEFAULT_CAPTURE_COOLDOWN_MS : configured.longValue();
  }

  /**
   * 伪故障导致的截图冷却(毫秒,{@code browser.capture.spuriousCooldownMs},默认 15000)
   *
   * <p>
   * 伪故障与「这个页面截不出图」是两回事:前者一次噪声风暴里会连撞几次,给 120 秒会把画面白关两分钟;
   * 所以单独一个更短的冷却。这个值原本硬编码在 {@code CapturePolicy} 里,提到配置是为了让运维
   * 能在噪声特别多的站点上自己调(调大到接近 captureCooldownMs 就等于不再区分两类失败)。
   */
  public static final String KEY_CAPTURE_SPURIOUS_COOLDOWN = "browser.capture.spuriousCooldownMs";

  /** 伪故障冷却默认值(毫秒) */
  private static final long DEFAULT_CAPTURE_SPURIOUS_COOLDOWN_MS = 15_000;

  /** 伪故障导致的截图冷却(毫秒) */
  static long captureSpuriousCooldownMs() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_CAPTURE_SPURIOUS_COOLDOWN), 0);
    return configured <= 0 ? DEFAULT_CAPTURE_SPURIOUS_COOLDOWN_MS : configured.longValue();
  }

  /**
   * execute_js 的单次时间预算(毫秒)
   *
   * <p>
   * 与 {@link #captureTimeoutMs()} 那组不同,这个键**允许配成 0**(= 不限制):有些脚本就是要在页面里
   * 等一个很慢的接口,把上限焊死会把本来能成的用例判死。所以这里不用 {@code positiveDouble}(它会把 0
   * 当成「没配」),而是显式区分「没配」与「配成 0」。
   */
  static double evalTimeoutMs(Integer override) {
    if (override != null) {
      return override; // 调用点显式指定,含 0 = 这一次不限制
    }
    String configured = ChromeBrowser.config(KEY_EVAL_TIMEOUT);
    if (configured == null || configured.isBlank()) {
      return DEFAULT_EVAL_TIMEOUT_MS;
    }
    try {
      double parsed = Double.parseDouble(configured.trim());
      return parsed < 0 ? DEFAULT_EVAL_TIMEOUT_MS : parsed;
    } catch (NumberFormatException e) {
      return DEFAULT_EVAL_TIMEOUT_MS;
    }
  }

  /** 命令级兜底超时(毫秒,0 = 关闭),见 {@link #KEY_COMMAND_TIMEOUT} */
  static long commandTimeoutMs() {
    String configured = ChromeBrowser.config(KEY_COMMAND_TIMEOUT);
    if (configured == null || configured.isBlank()) {
      return (long) DEFAULT_COMMAND_TIMEOUT_MS;
    }
    try {
      double parsed = Double.parseDouble(configured.trim());
      return parsed < 0 ? (long) DEFAULT_COMMAND_TIMEOUT_MS : (long) parsed;
    } catch (NumberFormatException e) {
      return (long) DEFAULT_COMMAND_TIMEOUT_MS;
    }
  }

  /**
   * 一次批量({@code commands})最多多少条,见 browser.command.maxPerBatch
   *
   * <p>
   * 原来写死在 ActionService 里(200)。批量上限与「服务端要扛多久」直接相关:超时、并发、
   * 网络保留深度都已经是可配的,唯独这一项调不了。
   */
  public static int commandMaxPerBatch() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_COMMAND_MAX_PER_BATCH), 0);
    return configured <= 0 ? DEFAULT_COMMAND_MAX_PER_BATCH : configured.intValue();
  }

  private static final String KEY_COMMAND_MAX_PER_BATCH = "browser.command.maxPerBatch";

  private static final int DEFAULT_COMMAND_MAX_PER_BATCH = 200;

  /** 每个任务保留多少个响应(带 body),见 browser.network.recentResponses */
  static int networkRecentResponses() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_NETWORK_RECENT_RESPONSES), 0);
    return configured <= 0 ? DEFAULT_NETWORK_RECENT_RESPONSES : configured.intValue();
  }

  /** 每个任务保留多少条请求/控制台记录,见 browser.network.requests */
  static int networkRequests() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_NETWORK_REQUESTS), 0);
    return configured <= 0 ? DEFAULT_NETWORK_REQUESTS : configured.intValue();
  }

  /**
   * 网络记录的保留深度(可配)
   *
   * <p>
   * 以前这两个数字是写死的:单条响应最多 10 万字符,100 条就是约 2000 万字符/任务,
   * 想调只能改代码。现在与其它上限一样走 browser.properties。
   */
  private static final String KEY_NETWORK_RECENT_RESPONSES = "browser.network.recentResponses";

  private static final String KEY_NETWORK_REQUESTS = "browser.network.requests";

  private static final int DEFAULT_NETWORK_RECENT_RESPONSES = 100;

  private static final int DEFAULT_NETWORK_REQUESTS = 200;

  /** 允许同时有多少条「已判定超时、底层仍在跑」的命令 */
  static int commandMaxStuck() {
    Double configured = positiveDouble(ChromeBrowser.config(KEY_COMMAND_MAX_STUCK), 0);
    return configured <= 0 ? DEFAULT_COMMAND_MAX_STUCK : configured.intValue();
  }

  /** 「要等」的命令的绝对上限(毫秒,0 = 不限制),见 {@link #KEY_COMMAND_HARD_TIMEOUT} */
  static long commandHardTimeoutMs() {
    String configured = ChromeBrowser.config(KEY_COMMAND_HARD_TIMEOUT);
    if (configured == null || configured.isBlank()) {
      return (long) DEFAULT_COMMAND_HARD_TIMEOUT_MS;
    }
    try {
      double parsed = Double.parseDouble(configured.trim());
      return parsed < 0 ? (long) DEFAULT_COMMAND_HARD_TIMEOUT_MS : (long) parsed;
    } catch (NumberFormatException e) {
      return (long) DEFAULT_COMMAND_HARD_TIMEOUT_MS;
    }
  }

  /** 网络事件记录模式:{@code lazy}(默认)/ {@code off} / {@code on},见 {@link #KEY_NETWORK_RECORD} */
  public static String networkRecordMode() {
    String configured = ChromeBrowser.config(KEY_NETWORK_RECORD);
    if (configured == null || configured.isBlank()) {
      return DEFAULT_NETWORK_RECORD;
    }
    String mode = configured.trim().toLowerCase(java.util.Locale.ROOT);
    return (mode.equals("on") || mode.equals("off") || mode.equals("lazy")) ? mode : DEFAULT_NETWORK_RECORD;
  }

  /** 读一个正整数配置:没配/配错/非正数都退回默认值 */
  private static double positiveDouble(String configured, double fallback) {
    if (configured == null) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(configured.trim());
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  /**
   * 跑一次 Playwright 调用,碰到「事件泵投递过来的伪故障」就重发一次
   *
   * <p>
   * 只给**重发无害**的调用用:截图/PDF 这类取证调用(写的是同一个文件)与只读查询。实测中自动截图
   * 会成串报 {@code Object doesn't exist: request@…},而页面完全正常 —— 那就是这个伪故障,
   * 重发一次基本都能拿到图(见 {@link ActionError#SPURIOUS_DISPATCH})。
   *
   * <p>
   * <b>动作类绝不能用它</b>:点击/提交重发可能造成重复提交。命令级的那套重发策略在
   * {@code ActionService#dispatchWithSpuriousRetry},那里按命令名分级。
   */
  static <T> T spuriousRetry(java.util.function.Supplier<T> call) {
    try (RetryBudget budget = RetryBudget.open(30000)) {
      for (int attempt = 1;; attempt++) {
        try { return call.get(); }
        catch (PlaywrightException error) {
          if (attempt >= 2 || !ActionError.isSpuriousDispatch(error.getMessage()) || !budget.retry()) throw error;
          try { Thread.sleep(120); }
          catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw error; }
        }
      }
    }
  }

  /** Automatic capture is opt-in; explicit screenshot commands remain available. */
  public static boolean captureEnabled() {
    String configured = ChromeBrowser.config(KEY_CAPTURE_ENABLED);
    return configured != null && Boolean.parseBoolean(configured.trim());
  }

  /**
   * 清理落盘产物:按保留时长/数量删掉截图、结构化文本、追踪日志与暂存文件
   *
   * <p>
   * <b>为什么要有它</b>:一次商标申请的操作就能攒下上百个追踪文件与几十张截图,长期跑下来磁盘只会
   * 单向增长。这里给出一个**显式**的清理入口(不做后台定时清理:删文件这种事不该在调用方不知情的
   * 情况下发生),支持两种口径:{@code olderThanHours}(默认 24 小时)与 {@code keepLatest}(每个任务
   * 目录至少保留最近几张)。
   *
   * @param scope {@code all}(默认)/ {@code data} / {@code trace} / {@code upload}
   * @param dryRun  默认 {@code true}:只统计不删。要真删必须显式传 {@code dryRun:false}
   * @return 删了多少文件、释放了多少字节,以及被跳过的原因
   */
  public RespBodyVo cleanup(String scope, Integer olderThanHours, Integer keepLatest, Boolean dryRun) {
    String target = scope == null || scope.isBlank() ? "all" : scope.trim().toLowerCase(java.util.Locale.ROOT);
    long cutoff = System.currentTimeMillis()
        - (olderThanHours == null ? 24L : Math.max(0, olderThanHours)) * 3600_000L;
    int keep = keepLatest == null ? 0 : Math.max(0, keepLatest);
    // 删文件是不可逆的:默认只预演,要真删必须显式关掉
    boolean preview = dryRun == null || dryRun;
    Kv report = new Kv();
    long[] totals = new long[] {0, 0};
    List<String> notes = new ArrayList<>();
    if ("all".equals(target) || "data".equals(target)) {
      Path data = Paths.get(DATA_DIR).toAbsolutePath().normalize();
      report.set("data", sweep(data, cutoff, keep, preview, totals, notes));
    }
    if ("all".equals(target) || "trace".equals(target)) {
      report.set("trace", sweep(CommandTraceLog.currentDir(), cutoff, keep, preview, totals, notes));
    }
    if ("all".equals(target) || "upload".equals(target)) {
      // 暂存文件是「等会儿要交给页面」的,按时间清会把正在用的文件删掉,所以只在显式点名 upload 时才动
      if ("upload".equals(target)) {
        report.set("upload", sweep(UploadStore.dir(), cutoff, keep, preview, totals, notes));
      } else {
        notes.add("upload 目录没动:暂存文件可能正在被某个任务使用,要清请显式指定 scope:\"upload\"");
      }
    }
    report.set("scope", target).set("olderThanHours", olderThanHours == null ? 24 : olderThanHours)
        .set("keepLatest", keep).set("dryRun", preview).set("deletedFiles", totals[0])
        .set("freedBytes", totals[1]);
    if (!notes.isEmpty()) {
      report.set("notes", notes);
    }
    return RespBodyVo.ok(report);
  }

  /** 扫一个目录(递归),删掉超时且不在「最近 keep 个」里的文件 */
  private static Kv sweep(Path root, long cutoff, int keep, boolean dryRun, long[] totals, List<String> notes) {
    Kv result = new Kv().set("dir", root.toString());
    if (root == null || !Files.isDirectory(root)) {
      result.set("skipped", "目录不存在");
      return result;
    }
    List<Path> files = new ArrayList<>();
    try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
      walk.filter(Files::isRegularFile).forEach(files::add);
    } catch (IOException e) {
      result.set("error", briefMessage(e.getMessage()));
      return result;
    }
    // 每个目录内按修改时间从新到旧排序,前 keep 个一律保留
    Map<Path, List<Path>> byDir = new java.util.LinkedHashMap<>();
    for (Path file : files) {
      byDir.computeIfAbsent(file.getParent(), key -> new ArrayList<>()).add(file);
    }
    int deleted = 0;
    long bytes = 0;
    for (Map.Entry<Path, List<Path>> entry : byDir.entrySet()) {
      List<Path> group = entry.getValue();
      group.sort(java.util.Comparator.comparingLong((Path path) -> modifiedAt(path)).reversed());
      for (int i = 0; i < group.size(); i++) {
        Path file = group.get(i);
        if (i < keep || modifiedAt(file) >= cutoff) {
          continue;
        }
        long size = sizeOf(file);
        if (dryRun) {
          deleted++;
          bytes += size;
          continue;
        }
        try {
          Files.deleteIfExists(file);
          deleted++;
          bytes += size;
        } catch (IOException e) {
          notes.add("删不掉:" + file + "(" + briefMessage(e.getMessage()) + ")");
        }
      }
    }
    totals[0] += deleted;
    totals[1] += bytes;
    result.set("deletedFiles", deleted).set("freedBytes", bytes).set("scannedFiles", files.size());
    return result;
  }

  private static long modifiedAt(Path path) {
    try {
      return Files.getLastModifiedTime(path).toMillis();
    } catch (IOException e) {
      return 0;
    }
  }

  private static long sizeOf(Path path) {
    try {
      return Files.size(path);
    } catch (IOException e) {
      return 0;
    }
  }

  /** 把页签文本 + 可交互结构化文本写成与截图同名的 .txt,返回对外 URL */
  private static String writeStateFile(BrowserInstance inst, int seq, String browserState, String text) {
    Path txt = dataDir(inst.id).resolve(seq + ".txt");
    try {
      Files.createDirectories(txt.getParent());
      Files.write(txt, (browserState + "\n\n" + text).getBytes(StandardCharsets.UTF_8));
      return "/" + DATA_DIR + "/" + inst.id + "/" + seq + ".txt";
    } catch (IOException e) {
      log.warn("任务 {} 第 {} 份结构化文本写文件失败:{}", inst.id, seq, e.getMessage());
      return null;
    }
  }

  /** 这个任务自己的标签页,index 可直接用于 switch_tab 与 close_tab(别的任务的页签不算在内) */
  private List<Kv> tabs(BrowserInstance inst) {
    return tabs(tabInfos(inst));
  }

  private static List<Kv> tabs(List<TabInfo> infos) {
    List<Kv> tabs = new ArrayList<>(infos.size());
    for (TabInfo info : infos) {
      // url 也走 safeUrl:原来直接调 page.url(),页签正在关闭时会抛,把一个只读查询变成失败
      tabs.add(Kv.by("index", info.index()).set("url", info.url()).set("title", info.title())
          .set("current", info.current()));
    }
    return tabs;
  }

  /** 文件超过引擎上限时的说明(含出路,按可行性排序) */
  private static String uploadTooLargeMessage(long fileSize) {
    return "upload_file 的文件超过引擎上限：" + fileSize + " 字节 > "
        + UploadStore.ENGINE_MAX_BYTES + " 字节（50MB，browser.upload.maxBytes 的默认值同此）。"
        + "原因是本服务用 connectOverCDP 附着浏览器，Playwright 把这类浏览器视为「不与本机同址」，"
        + "它的 setInputFiles 对这类浏览器有 50MB 的传输上限且不可配置。"
        + "出路（按优先级）：① 用 selector 而不是 index 定位（会自动改走 CDP 直传，本机不受 50MB 限制）；"
        + "② 改用页面自身的上传接口（HTTP 直接 POST 到站点）；③ 让站点接受分片或远程地址。";
  }

  /**
   * 超过引擎上限的文件:用 CDP 的 {@code DOM.setFileInputFiles} 把**本地路径**直接交给浏览器。
   *
   * <p>
   * Playwright 的 setInputFiles 会走它自己的文件传输通道,而它对 connectOverCDP 附着的浏览器
   * (本服务一律如此)有 50MB 上限。浏览器就在本机,CDP 这条路上压根不需要传输 —— 把路径交给它即可。
   * 这条路是 DevTools 自己用的那条,所以浏览器照常派发 change 事件,后面的回读逻辑不受影响。
   *
   * @return {@code null} 表示文件已经交给 input(调用方继续走常规回执:回读、changed 等);
   *         非 null 是失败回执
   */
  private static RespBodyVo uploadFileOverCdp(BrowserInstance inst, String frame, String selector, Path file) {
    com.microsoft.playwright.CDPSession session = null;
    try {
      Frame root = frame == null || frame.isBlank() ? inst.page.mainFrame() : frameOf(inst, frame);
      session = inst.page.context().newCDPSession(root);
      // 这一版 Playwright 的 CDPSession.send 收的是 Gson 的 JsonObject,不是 java.util.Map
      com.google.gson.JsonObject document = session.send("DOM.getDocument", new com.google.gson.JsonObject());
      com.google.gson.JsonObject rootNode = document.has("root") ? document.getAsJsonObject("root") : null;
      if (rootNode == null || !rootNode.has("nodeId")) {
        return RespBodyVo.fail("upload_file 走 CDP 传大文件失败：拿不到文档根节点（DOM.getDocument 没回 nodeId）");
      }
      com.google.gson.JsonObject query = new com.google.gson.JsonObject();
      query.addProperty("nodeId", rootNode.get("nodeId").getAsInt());
      query.addProperty("selector", selector);
      com.google.gson.JsonObject found = session.send("DOM.querySelector", query);
      int targetNodeId = found.has("nodeId") ? found.get("nodeId").getAsInt() : 0;
      if (targetNodeId == 0) {
        return RespBodyVo.fail(locateFailure("upload_file", "selector=" + selector,
            new PlaywrightException(ActionError.ELEMENT_NOT_FOUND
                + " upload_file 的选择器在页面里匹配到 0 个元素")));
      }
      com.google.gson.JsonArray files = new com.google.gson.JsonArray();
      files.add(file.toString());
      com.google.gson.JsonObject setFiles = new com.google.gson.JsonObject();
      setFiles.add("files", files);
      setFiles.addProperty("nodeId", targetNodeId);
      session.send("DOM.setFileInputFiles", setFiles);
      return null;
    } catch (PlaywrightException e) {
      return RespBodyVo.fail("upload_file 走 CDP 传大文件失败：" + briefMessage(e.getMessage())
          + "（文件 " + UploadStore.sizeOf(file) + " 字节，超过 Playwright 的 50MB 上限）");
    } catch (RuntimeException e) {
      return RespBodyVo.fail("upload_file 走 CDP 传大文件失败：" + briefMessage(e.getMessage()));
    } finally {
      if (session != null) {
        try {
          session.detach();
        } catch (RuntimeException ignored) {
          // 会话已经断了:没什么可做的
        }
      }
    }
  }

  private static String safeTitle(Page page) {
    try {
      return page.title();
    } catch (PlaywrightException e) {
      return "";
    }
  }

  /**
   * 把元素索引解析成定位器
   *
   * <p>
   * 优先使用最近一次 get_browser_state 的 DOM 树快照,索引即结构化文本里的 [index]; 还没有快照时回退为 CSS
   * 选择器顺序索引。
   *
   * @return 索引越界或没有对应元素时返回 null
   */
  private Locator resolveIndex(BrowserInstance inst, int index, String selector) {
    CommandControl.checkpoint("locating");
    if (inst.snapshotInvalidated) { return null; }
    DOMState state = inst.domState;
    if (state != null) {
      DOMElementNode node = state.getSelectorMap().get(index);
      if (node == null) {
        return null;
      }
      // 带 frame 的快照里,索引可能属于某个 iframe:xpath 必须**相对该 frame 的 document** 求值。
      // 索引里已经带了 frame 信息,所以调用方不必传 frame 参数(见 get_browser_state 的 includeFrames)
      Frame frame = frameForIndex(inst, state, index);
      if (frame == null) {
        return inst.page.locator("xpath=/" + node.getXpath()).first();
      }
      return frame.locator("xpath=/" + node.getXpath()).first();
    }
    if (selector == null) {
      return null;
    }
    int size = inst.page.locator(selector).count();
    if (index < 0 || index >= size) {
      return null;
    }
    return inst.page.locator(selector).nth(index);
  }

  /**
   * 取某个索引所属的 frame;返回 null 表示「就在顶层文档里」
   *
   * <p>
   * frame 是运行期对象,页面一导航或 iframe 被重建,快照里那个句柄就 detach 了。所以这里先按 URL 在**当前**
   * 的 frame 树里重新认一次(同 URL 只认第一个,认不出来再退回快照句柄)。这样做的好处是:同一个快照里的
   * 索引在 iframe 重新加载之后仍然可用,不会报一句「元素不存在」就让人重取快照。
   */
  private static Frame frameForIndex(BrowserInstance inst, DOMState state, int index) {
    if (state == null) {
      // 没有快照时索引走的是「CSS 选择器索引空间」,只在顶层文档里数,没有 frame 可路由
      return null;
    }
    FrameSnapshot snapshot = state.frameOf(index);
    if (snapshot == null || snapshot.main) {
      return null;
    }
    Frame current = findFrameByUrl(inst, snapshot.url, snapshot.name);
    if (current != null) {
      return current;
    }
    // 认不出来(URL 也变了)就退回快照时的句柄:能用就用,不能用会让上层报元素不存在
    return snapshot.frame == null || snapshot.frame.isDetached() ? null : snapshot.frame;
  }

  /** 在当前 frame 树里按 URL(其次 name)认一个 frame */
  private static Frame findFrameByUrl(BrowserInstance inst, String url, String name) {
    try {
      for (DomService.FrameNode node : DomService.frameTree(inst.page)) {
        if (node.parentIndex < 0) {
          continue;
        }
        String candidate = safeFrameUrl(node.frame);
        if (url != null && !url.isEmpty() && url.equals(candidate)) {
          return node.frame;
        }
      }
      if (name != null && !name.isEmpty()) {
        for (DomService.FrameNode node : DomService.frameTree(inst.page)) {
          if (node.parentIndex < 0) {
            continue;
          }
          if (name.equals(safeFrameName(node.frame))) {
            return node.frame;
          }
        }
      }
    } catch (PlaywrightException e) {
      return null;
    }
    return null;
  }

  /**
   * 按 {@code frame} 参数取一个 frame
   *
   * <p>
   * 给「按选择器 / 按文本」这类**不带索引**的命令用:它们的定位目标是 {@code page.locator(...)},够不着
   * iframe 内部。取值可以是:
   * <ul>
   * <li>整数或数字串:frame 序号(见 {@code list_frames} 的 {@code index},0 是主 frame);</li>
   * <li>字符串:按 URL / name 子串匹配,例如 {@code "exmail.qq.com"}。</li>
   * </ul>
   *
   * @return 命中的 frame;{@code frame} 参数为空时返回 {@code page.mainFrame()}
   * @throws IllegalArgumentException 指定了但没匹配到
   */
  static Frame frameOf(BrowserInstance inst, Object frame) {
    String wanted = frame == null ? null : String.valueOf(frame).trim();
    if (wanted == null || wanted.isEmpty()) {
      return inst.page.mainFrame();
    }
    List<DomService.FrameNode> nodes = DomService.frameTree(inst.page);
    Integer ordinal = null;
    try {
      ordinal = Integer.valueOf(wanted);
    } catch (NumberFormatException ignored) {
      // 不是数字就按 URL / name 子串匹配
    }
    if (ordinal != null) {
      if (ordinal < 0 || ordinal >= nodes.size()) {
        throw new IllegalArgumentException("frame 序号越界：" + ordinal + "，当前共 " + nodes.size()
            + " 个 frame（0 是主 frame），用 list_frames 看清单");
      }
      return nodes.get(ordinal).frame;
    }
    for (DomService.FrameNode node : nodes) {
      String url = safeFrameUrl(node.frame);
      String name = safeFrameName(node.frame);
      if ((url != null && url.contains(wanted)) || (name != null && name.contains(wanted))) {
        return node.frame;
      }
    }
    StringBuilder available = new StringBuilder();
    for (int i = 0; i < nodes.size(); i++) {
      if (available.length() > 0) {
        available.append(" / ");
      }
      available.append(i).append(':').append(safeFrameUrl(nodes.get(i).frame));
    }
    throw new IllegalArgumentException("没有匹配 frame 的 frame：" + wanted + "（可用：" + available
        + "；也可以用 list_frames 看清单）");
  }

  /** 索引越界时补充说明,提醒客户端索引应当来自 get_browser_state */
  private static String indexHint(BrowserInstance inst) {
    DOMState state = inst.domState;
    if (state == null) {
      return ",当前没有页面快照,请先调用 get_browser_state 获取元素索引";
    }
    return "," + snapshotSuffix(inst);
  }

  /**
   * 一句话说清「当前这份索引的来历」
   *
   * <p>
   * <b>为什么要把这些数字放进报错里</b>:P3 那类问题的共性是「错误信息描述现象,但不指向原因,也不给动作」——
   * 拿到「索引越界」或「元素已脱离页面」之后,调用方只能自己想到「是不是快照过期了」,再去取一次快照对比。
   * 把「快照建于 12.3 秒前、共 38 个可交互元素(0–37)、这期间页面发生过 3 次 DOM 变更」直接写在报错里,
   * 一眼就能判断是索引取错了、还是页面早就变了。
   */
  private static String snapshotSuffix(BrowserInstance inst) {
    DOMState state = inst.domState;
    if (state == null) {
      return "当前没有页面快照,请先调用 get_browser_state 获取元素索引";
    }
    int total = state.getSelectorMap() == null ? 0 : state.getSelectorMap().size();
    StringBuilder sb = new StringBuilder("当前索引来自快照(");
    long age = inst.domStateAt <= 0 ? -1 : System.currentTimeMillis() - inst.domStateAt;
    if (age >= 0) {
      sb.append(String.format(java.util.Locale.ROOT, "%.1f 秒前", age / 1000.0));
    } else {
      sb.append("时间未知");
    }
    sb.append("),共 ").append(total).append(" 个可交互元素");
    if (total > 0) {
      sb.append("(合法区间 0-").append(total - 1).append(")");
    }
    if (inst.domStateMutations > 0) {
      int now = readMutationCount(inst);
      int delta = now - inst.domStateMutations;
      if (delta > 0) {
        sb.append(",这期间页面发生过 ").append(delta).append(" 次 DOM 变更");
      }
    }
    if (state.hasFrames()) {
      sb.append(",含 ").append(state.getFrames().size()).append(" 个 frame(索引已全局编号,自动路由)");
    }
    sb.append("。页面变化后索引会全部重算,请重新调用 get_browser_state,或改用 *_by_selector 这类不依赖索引的命令");
    return sb.toString();
  }

  /** 给一份快照记上「什么时候建的」与「当时页面变过多少次」,供报错时解释索引为什么失效 */
  private static void recordSnapshot(BrowserInstance inst, DOMState state) {
    inst.snapshotVersion.incrementAndGet();
    inst.domState = state;
    inst.snapshotInvalidated = false;
    inst.domStateAt = System.currentTimeMillis();
    inst.domStateMutations = readMutationCount(inst);
  }

  /**
   * 实例不存在
   *
   * <p>
   * <b>为什么要带上服务启动时间</b>:P5 那次实测里,服务重启(进程换了一对 PID)之后操作原任务拿到的是
   * {@code retryable:false} + 「没有找到对应的浏览器实例」,于是第一反应是「id 是不是写错了」——真实原因
   * 是**实例只在内存里,重启即失效**。把「服务于 X 启动」写进报错,这件事就不用靠人再想一遍,也不会被
   * {@code retryable:false} 误导(它不是「这个 id 不存在」,而是「这个进程里没有这个 id」)。
   */
  /** No task means nothing ran, so callers must not be told to observe a page for side effects. */
  private static RespBodyVo taskNotFound(String message) {
    RespBodyVo failure = RespBodyVo.fail("[" + ActionError.TASK_NOT_FOUND + "] " + message);
    failure.setData(Kv.by("errorCode", ActionError.TASK_NOT_FOUND).set("retryable", false)
        .set("actionExecuted", false).set("actionStatus", "not-started"));
    return failure;
  }

  private static RespBodyVo notFound(Long browserId) {
    StringBuilder message = new StringBuilder("没有找到对应的浏览器实例：").append(browserId);
    message.append("（本服务进程启动于 ").append(STARTED_AT_TEXT)
        .append(",任务实例只存在内存里、重启即失效。先用 list_tasks 看现存任务;"
            + "确认是重启导致的话重新 start 一个即可——登录态在 profile 里,不会因为这个丢）");
    return taskNotFound(message.toString());
  }

  /**
   * 按索引取元素,索引必须来自最近一次 get_browser_state
   *
   * @return 越界或没有快照时返回 null
   */
  private Locator locatorOf(BrowserInstance inst, int index) {
    return resolveIndex(inst, index, null);
  }

  /** 元素操作失败时的提示:超时只表示未满足可操作条件，完整调用日志用于区分具体原因 */
  private static String actionFailure(String action, PlaywrightException e) {
    return ActionError.describe(action, e.getMessage()) + ActionError.candidates(e.getMessage());
  }

  /** 等待类接口失败时的提示:等待超时和元素失效不是一回事 */
  private static String waitFailure(String action, PlaywrightException e) {
    String message = briefMessage(e.getMessage());
    if (message.startsWith("Timeout")) {
      return action + " 超时：等待时间内条件一直没有满足";
    }
    return action + " 失败：" + message;
  }

  /**
   * 选择器/文本/角色/标签定位失败时的提示
   *
   * <p>
   * 这些接口和快照索引无关,所以不能说「请重新调用 get_browser_state」;超时基本都是元素不存在或不可见 (实测百度首页的搜索框 #kw
   * 被隐藏,fill 会等满 5 秒后失败)。
   */
  private static String locateFailure(String action, String target, PlaywrightException e) {
    return ActionError.describe(action, e.getMessage()) + ": " + target + ActionError.candidates(e.getMessage());
  }

  /** 按索引做一次点击类操作(dblclick/hover/focus/check/uncheck 共用),带索引失效重试 */
  private RespBodyVo clickLike(Long browserId, int index, String action, Consumer<Locator> consumer) {
    return clickLike(browserId, index, action, consumer, false);
  }

  private RespBodyVo clickLike(Long browserId, int index, String action, Consumer<Locator> consumer,
      boolean withReceipt) {
    return clickLike(browserId, index, action, consumer, withReceipt, null);
  }

  /**
   * 按索引点击类动作的统一入口
   *
   * <p>
   * {@code mode} 非空时走「原生 → JS 派发」的降级链(见 {@link #clickWithMode}),并把这次实际用的方式
   * 写进回执的 {@code data.mode};不传 mode 时保持原来的行为(只有原生点击)。
   */
  private RespBodyVo clickLike(Long browserId, int index, String action, Consumer<Locator> consumer,
      boolean withReceipt, String mode) {
    return withInstance(browserId, inst -> {
      if (mode == null) {
        return indexAction(inst, index, action, null, consumer, withReceipt);
      }
      ActionOutcome outcome = new ActionOutcome();
      return indexAction(inst, index, action, null,
          (locator) -> clickWithMode(locator, mode, outcome, () -> consumer.accept(locator)), withReceipt,
          outcome.extra);
    });
  }

  /** 按索引读取一个值,返回 data.<key> */
  private RespBodyVo read(Long browserId, int index, String action, String key, Function<Locator, Object> reader) {
    return withInstance(browserId, inst -> {
      Locator locator = locatorOf(inst, index);
      if (locator == null) {
        return RespBodyVo.fail(action + " 索引越界: " + index + indexHint(inst));
      }
      try {
        return RespBodyVo.ok(Kv.by(key, reader.apply(locator)));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure(action, e));
      }
    });
  }

  /**
   * 选择器定位的根:不传 {@code frame} 就是主 frame,传了就把选择器限定在指定 frame 里
   *
   * <p>
   * 按选择器 / 按文本的命令用的是 {@code page.locator(...)},天生够不着 iframe 内部(跨域 iframe 里
   * {@code document.querySelector} 也穿不透)。要给这类命令加上 frame 能力,只需要换定位的根 ——
   * Playwright 的 {@code frame.locator(...)} 是在该 frame 自己的文档里求值的。
   *
   * @param frame frame 序号(0 是主 frame,见 {@code list_frames})或 URL/name 子串;为空表示主 frame
   * @throws IllegalArgumentException 指定了但没匹配到
   */
  private static Locator locatorIn(BrowserInstance inst, String frame, String selector) {
    return frameOf(inst, frame).locator(selector).first();
  }

  /** 可见性扫描的上限:匹配到几百个时不必每个都问一遍,前 20 个里挑得到就够了 */
  private static final int VISIBLE_SCAN_LIMIT = 20;

  /**
   * 动作类命令的选择器定位结果
   *
   * <p>
   * 与 {@code locator.first()} 的差别有两条,都是 2026-09-25 在 B 站投稿页上踩出来的:
   *
   * <ul>
   * <li><b>匹配到 0 个就当场失败</b>,不等到可操作性超时再报 {@code ACTION_TIMEOUT} ——
   * 后者会让调用方以为「元素在、只是不可点」,于是去查监听器、查遮挡,方向全错。</li>
   * <li><b>优先挑可见的那个</b>。站点的同名控件常常有两份,一份在表单里、一份在隐藏的弹窗里
   * (B 站的标签输入框就是:真正的在 {@code .tag-input-wrp} 里,另一份在 {@code bcc-dialog__body} 里
   * 且是 0×0)。{@code .first()} 按文档顺序取,取到的可能正好是隐藏那份,于是「明明有元素却怎么都点不动」。</li>
   * </ul>
   */
  private static final class ActionTarget {
    final Locator locator;
    final int matched;
    final int chosenIndex;
    final int scanned;
    /**
     * 匹配到的元素**一个可见的都没有**
     *
     * <p>
     * 这种情况**不能当场失败**:{@code input_text_by_selector} 在 auto 模式下走的正是
     * 「原生输入不可操作 → 退回 JS 设值」这条降级链,而 JS 设值对隐藏字段是完全有效的
     * (实测 {@code type=hidden} 的字段就是这么填进去的,见 BrowserActionUpgradeTest)。
     * 当场判死会把一条本来能成的命令挡掉,所以这里只**记下来**,失败时再用它把原因说清。
     */
    final boolean allHidden;

    /**
     * 这次用的是调用方**显式指定的序号**({@code nth})
     *
     * <p>
     * 与"服务端自己挑的"要分开说:调用方写了 {@code nth} 就是"我就要第 N 个",此时**不做可见性挑选**
     * (挑了就不是他要的那个了),回执里也要写明这一点,免得他以为服务端又替他选了一个。
     */
    final boolean explicitNth;

    ActionTarget(Locator locator, int matched, int chosenIndex, int scanned, boolean allHidden) {
      this(locator, matched, chosenIndex, scanned, allHidden, false);
    }

    ActionTarget(Locator locator, int matched, int chosenIndex, int scanned, boolean allHidden,
        boolean explicitNth) {
      this.locator = locator;
      this.matched = matched;
      this.chosenIndex = chosenIndex;
      this.scanned = scanned;
      this.allHidden = allHidden;
      this.explicitNth = explicitNth;
    }

    /** 写进回执的选择器解析摘要;只有一个匹配且可见时只报数量 */
    Kv describe() {
      Kv kv = Kv.by("matched", matched);
      if (explicitNth) {
        kv.set("chosenIndex", chosenIndex).set("explicitNth", true).set("selectorNote",
            "按调用方指定的 nth=" + chosenIndex + " 定位（该选择器共匹配 " + matched
                + " 个元素）；显式指定时不做可见性挑选");
        return kv;
      }
      if (matched > 1) {
        kv.set("chosenIndex", chosenIndex).set("scanned", scanned).set("selectorNote",
            "选择器匹配到 " + matched + " 个元素,这次用的是第 " + chosenIndex
                + " 个（优先中心点可接收事件的可见元素，否则取首个可见元素）;要精确指定就传 nth,或把选择器写得更具体");
      }
      if (allHidden) {
        kv.set("visibleMatched", 0).set("hiddenMatchNote",
            "选择器匹配到 " + matched + " 个元素,但可见的 0 个:页面上的同名控件常有两份"
                + "(一份在表单里、一份在隐藏的弹窗里)。原生输入/点击对它一定会失败,"
                + "auto 模式会退回 JS 设值(有效,但 committed=false)");
      }
      return kv;
    }

    /** 失败提示的尾巴:把「匹配到几个、可见几个、这次用的是哪个」直接说清,省掉一次 get_element_count */
    String failureSuffix() {
      StringBuilder sb = new StringBuilder();
      if (allHidden) {
        sb.append("（该选择器匹配到 ").append(matched).append(" 个元素，可见的 0 个："
            + "定位到的就是隐藏副本。要么把选择器写具体，要么先让宿主控件把容器显出来；"
            + "隐藏字段确实可以填，但要用 auto 模式走 JS 设值）");
      } else if (matched > 1) {
        sb.append("（该选择器共匹配到 ").append(matched).append(" 个元素，这次定位的是第 ")
            .append(chosenIndex).append(" 个）");
      }
      return sb.toString();
    }
  }

  /**
   * 动作类命令的选择器定位:先 count，再优先挑中心点可接收事件的可见元素
   *
   * <p>
   * <b>只给「动作」用</b>,不要用在等待类命令上({@code wait_for_element} 等的就是「现在还没有」,
   * 匹配 0 个完全正常),也不要用在 {@code upload_file} 上(站点上的 file input 几乎都是隐藏的,
   * 「挑可见的」会把唯一正确的那个排除掉)。
   *
   * <p>
   * 匹配到元素但**全都不可见**时**不失败**:JS 派发点击与 JS 设值对隐藏节点都有效,auto 模式的降级链
   * 正依赖这一点(见 {@link ActionTarget#allHidden})。这时只把「可见 0 个」记下来。
   *
   * @param root     定位的根 frame(主 frame 或指定 frame)
   * @param selector CSS 选择器
   * @param action   命令名,只用于错误信息
   * @throws PlaywrightException 匹配 0 个({@link ActionError#ELEMENT_NOT_FOUND})
   */
  /** Leading tag of a selector such as {@code textarea[name=x]}. */
  private static final Pattern SELECTOR_TAG = Pattern.compile("^\\s*([A-Za-z][\\w-]*)");

  /**
   * Elements with the selector's tag, written as selectors, so a wrong attribute shows its fix.
   * Empty when the selector has no leading tag or the page cannot be read.
   */
  static String similarElements(Frame root, String selector) {
    java.util.regex.Matcher tag = SELECTOR_TAG.matcher(selector);
    if (!tag.find()) {
      return "";
    }
    try {
      Object found = root.evaluate("tag => [...document.querySelectorAll(tag)].slice(0, 5).map(e => {"
          + " const attr = ['id', 'name', 'aria-label', 'placeholder', 'type'].find(a => e.getAttribute(a));"
          + " return attr === 'id' ? tag + '#' + e.id : attr ? tag + '[' + attr + '=\"' + e.getAttribute(attr) + '\"]' : tag; })",
          tag.group(1));
      if (found instanceof List<?> list && !list.isEmpty()) {
        return ActionError.CANDIDATES_MARK + "的 " + tag.group(1) + "：" + list.stream().map(String::valueOf)
            .collect(java.util.stream.Collectors.joining(", "));
      }
      return ActionError.CANDIDATES_MARK + "没有 " + tag.group(1) + " 元素";
    } catch (RuntimeException e) {
      return "";
    }
  }

  static ActionTarget resolveActionTarget(Frame root, String selector, String action) {
    return resolveActionTarget(root, selector, action, null);
  }

  /**
   * 同上,调用方可以传 {@code nth} **显式指定**要第几个匹配
   *
   * <p>
   * <b>为什么需要它</b>:选择器命中多个是常态(列表里同款的按钮、页面上同名的输入框),而「取第一个
   * 可见的」是服务端替调用方做的猜测。实测在政府网站的搜索分页上,{@code a[data-ui='...'][data-locationhref*='p=2']}
   * 同时命中「页码 2」和「下一页」两个链接(它们的 href 一样),回执只说 {@code matched=2},调用方没法
   * 指定"我就要页码那个",只能去猜服务端挑了哪个。
   *
   * <p>
   * 传了 {@code nth} 就**不再做可见性挑选**(挑了就不是他要的那个),只校验序号在范围内,越界时报出总数。
   */
  static ActionTarget resolveActionTarget(Frame root, String selector, String action, Integer nth) {
    int matched = root.locator(selector).count();
    if (matched == 0) {
      throw new PlaywrightException(ActionError.ELEMENT_NOT_FOUND + " " + action + " 的选择器 " + selector
          + " 在页面里匹配到 0 个元素:这不是超时也不是被遮挡 —— "
          + "先 get_element_count 复核数量,再检查选择器里的父子/兄弟关系(input 未必在它所属的面板元素里面)"
          + similarElements(root, selector));
    }
    if (nth != null) {
      if (nth < 0 || nth >= matched) {
        throw new PlaywrightException(ActionError.ELEMENT_NOT_FOUND + " " + action + " 的 nth 越界：" + nth
            + "，该选择器共匹配 " + matched + " 个元素（nth 从 0 开始，用 get_element_count 或 list_tables 看清单）");
      }
      return new ActionTarget(root.locator(selector).nth(nth), matched, nth, matched, false, true);
    }
    int scanned = Math.min(matched, VISIBLE_SCAN_LIMIT);
    int chosen = -1;
    for (int i = 0; i < scanned; i++) {
      if (root.locator(selector).nth(i).isVisible()) {
        if (chosen < 0) chosen = i;
        // isVisible 不包含遮挡检查；多层弹窗中后面的按钮也可能可见。
        boolean receivesEvents = Boolean.TRUE.equals(root.locator(selector).nth(i).evaluate("""
            el => {
              const r = el.getBoundingClientRect();
              const hit = el.ownerDocument.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2);
              return !!hit && (hit === el || el.contains(hit));
            }
            """));
        if (receivesEvents) {
          chosen = i;
          break;
        }
      }
    }
    boolean allHidden = chosen < 0;
    int pick = allHidden ? 0 : chosen;
    Locator locator = pick == 0 ? root.locator(selector).first() : root.locator(selector).nth(pick);
    return new ActionTarget(locator, matched, pick, scanned, allHidden);
  }

  private static RespBodyVo act(String action, Locator locator, Consumer<Locator> consumer) {
    return act(action, locator, consumer, null);
  }

  /**
   * @param target 选择器/文本/角色这类定位描述,失败提示里带上它;按索引定位时传 null
   */
  private static RespBodyVo act(String action, Locator locator, Consumer<Locator> consumer, String target) {
    try {
      consumer.accept(locator);
    } catch (PlaywrightException e) {
      return RespBodyVo.fail(target == null ? actionFailure(action, e) : locateFailure(action, target, e));
    }
    return RespBodyVo.ok();
  }

  private static void requireEditable(Locator locator) {
    // Return the actual reason before spending the timeout waiting on a read-only
    // date picker.
    if (locator.count() > 0) {
      if (!locator.isEnabled())
        throw new PlaywrightException("ELEMENT_DISABLED");
      if ("true".equals(locator.getAttribute("aria-readonly")) || locator.getAttribute("readonly") != null)
        throw new PlaywrightException("ELEMENT_READ_ONLY");
    }
  }

  private static void fillEditable(Locator locator, String value) {
    requireEditable(locator);
    locator.fill(value, new Locator.FillOptions().setTimeout(actionTimeoutMs()));
  }

  /**
   * 动作类命令的超时(毫秒)
   *
   * <p>默认 5 秒,按索引操作元素时「元素已失效就尽快失败」；但有的站点(实测 ant-design 的
   * SPA)可操作性检查本身就要好几秒,5 秒会把本来能成的点击判死。用
   * {@code browser.action.timeoutMs} 调大,或按次传 {@code timeoutMs}。
   */
  private static double actionTimeoutMs() {
    String configured = ChromeBrowser.config(KEY_ACTION_TIMEOUT);
    if (configured == null) {
      return INDEX_ACTION_TIMEOUT_MS;
    }
    try {
      double parsed = Double.parseDouble(configured.trim());
      return parsed > 0 ? parsed : INDEX_ACTION_TIMEOUT_MS;
    } catch (NumberFormatException e) {
      return INDEX_ACTION_TIMEOUT_MS;
    }
  }

  /** 按次覆盖的超时:没传就用全局配置 */
  private static double actionTimeoutMs(Integer timeoutMs) {
    CommandControl.checkpoint("action");
    double configured = timeoutMs == null || timeoutMs <= 0 ? actionTimeoutMs() : timeoutMs;
    RetryBudget budget = RetryBudget.current();
    return budget == null ? configured : Math.max(1, Math.min(configured, budget.remainingMs()));
  }

  /** 原生点击超时后是否自动降级为 JS 派发事件 */
  private static boolean jsFallbackEnabled() {
    String configured = ChromeBrowser.config(KEY_JS_FALLBACK);
    return configured == null || Boolean.parseBoolean(configured);
  }

  /** 原生点击失败后是否自动改用真实鼠标点击(排在 JS 派发之前) */
  private static boolean mouseFallbackEnabled() {
    String configured = ChromeBrowser.config(KEY_MOUSE_FALLBACK);
    return configured == null || Boolean.parseBoolean(configured);
  }

  private static boolean scriptAction() {
    CommandControl control = CommandControl.current();
    return control != null && control.script != null;
  }

  private static void nativeClick(Locator locator, Integer timeoutMs) {
    double budget = actionTimeoutMs(timeoutMs);
    if (timeoutMs == null && scriptAction()) {
      budget = ActionProbe.pointerTimeout(locator, budget);
    }
    locator.click(new Locator.ClickOptions().setTimeout(budget));
  }

  private static Locator.ClickOptions clickOptions(Integer timeoutMs) {
    return new Locator.ClickOptions().setTimeout(actionTimeoutMs(timeoutMs));
  }

  // ==================== 点击方式:原生 / JS 派发 / 自动降级 ====================

  /**
   * 用 JS 派发完整鼠标事件序列点击
   *
   * <p>
   * 有的站点(ant-design 的 Vue SPA 最典型)上 Playwright 的可操作性检查会一直不满足:元素明明在
   * 那里、点上去也该有反应,接口却等满超时返回「等待元素可操作超时」。这时唯一稳的办法就是在页面里
   * 直接派发事件——这也是这类站点上人手排障时最先试的一招。这里把它做成命令的一等选项,免得每个
   * 调用方都自己写一遍 {@code execute_js}。
   *
   * <p>
   * 顺带处理两种特例:复选框/单选框在事件派发后若 {@code checked} 没变,显式改一次并补
   * {@code input}/{@code change};元素先滚进视口,免得点到视口外的坐标。
   */
  private static final String JS_CLICK = """
      (el) => {
        if (!el) return 'no-element';
        try { el.scrollIntoView({block: 'center', inline: 'center'}); } catch (e) {}
        const rect = el.getBoundingClientRect();
        const at = {clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2};
        const base = {bubbles: true, cancelable: true, view: window, ...at};
        const wasChecked = el.checked;
        for (const type of ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click']) {
          const Ctor = (type.startsWith('pointer') && window.PointerEvent) ? window.PointerEvent : MouseEvent;
          el.dispatchEvent(new Ctor(type, base));
        }
        if ((el.type === 'checkbox' || el.type === 'radio') && el.checked === wasChecked) {
          el.checked = !wasChecked;
          el.dispatchEvent(new Event('input', {bubbles: true}));
          el.dispatchEvent(new Event('change', {bubbles: true}));
        }
        return el.tagName;
      }
      """;

  /** JS 设值:走原生 setter 再派发 input/change,对「元素不可见但必须填」的字段是唯一办法 */
  private static final String JS_SET_VALUE = """
      (el, value) => {
        if (!el) return 'no-element';
        const proto = el instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype
            : el instanceof HTMLSelectElement ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
        const descriptor = Object.getOwnPropertyDescriptor(proto, 'value');
        if (descriptor && descriptor.set) { descriptor.set.call(el, value); } else { el.value = value; }
        el.dispatchEvent(new Event('input', {bubbles: true}));
        el.dispatchEvent(new Event('change', {bubbles: true}));
        return el.value;
      }
      """;

  /**
   * 一次动作实际用的方式
   *
   * <p>
   * 回执要如实说明「这次是原生点击还是 JS 降级」,而回执是在动作**之后**才组装的:所以这里持有一个
   * Kv,动作过程中往里写,回执组装时读到的就是最终值(直接传一个「当时算好的 Kv」会被 Java 的
   * 立即求值坑到——拿到的是动作前的默认值)。
   */
  private static final class ActionOutcome {
    final Kv extra = new Kv();
    String mode = "native";
    String fallbackReason;
    String blocker;
    String timeoutHint;

    /** 把当前状态写进与回执共享的 Kv */
    void record() {
      extra.set("mode", mode).set("actualMode", mode);
      if (fallbackReason != null) {
        extra.set("fallbackReason", fallbackReason).set("fallbackFrom", "native");
        if ("js".equals(mode)) {
          extra.set("note", "原生点击没成功(通常是元素可操作性检查不满足),已降级为 JS 派发事件。"
              + "注意:**JS 派发不保证生效**——实测部分站点(ant-design 的 Modal.confirm 确定按钮、"
              + "对话框右上角关闭按钮)只认真实鼠标事件,遇到「点了没反应」请用 mode:\"mouse\" 重试");
        } else {
          extra.set("note", "原生点击没成功(可操作性检查不满足),已改用真实鼠标点击"
              + "(跳过检查,但事件仍是浏览器真实事件);这类站点上这是正常现象,不是配置错了");
        }
      }
      if (timeoutHint != null) {
        extra.set("hint", timeoutHint);
      }
    }
  }

  /**
   * 按方式执行一次点击类动作
   *
   * <p>
   * {@code auto}(默认)只在未发现遮挡的普通失败时使用 **原生点击 → 真实鼠标 → JS 派发**。
   * 对象释放异常可能发生在操作之后，必须交给观察层处理，不能补点。
   *
   * <ol>
   * <li><b>原生</b>({@code locator.click})带可操作性检查:可见、稳定、不被遮挡、能接收事件,
   * 检查不满足就等满超时;</li>
   * <li><b>真实鼠标</b>({@code page.mouse.click} 打在元素盒子中心)跳过这些检查,但派发出的仍是
   * **浏览器真实事件**——实测 ant-design 的 {@code Modal.confirm} 确定按钮、对话框右上角 ×
   * 只认这一种,JS 派发完全无效(点了没反应、弹窗不关,反复点还会把确认框一层层叠起来);</li>
   * <li><b>JS 派发</b>是最后手段,对「必须走框架/真实事件」的按钮**可能完全无效**,所以回执只声明
   * 「已执行」,不再谎称「已成功」。</li>
   * </ol>
   *
   * <p>
   * 另外,点击**之前**先做一次命中测试:目标中心点上命中的若是别的元素(常见:用户服务协议层
   * {@code .agreement-container}、弹窗遮罩),就写进回执的 {@code coveredBy}——这是「点了没反应」
   * 最常见的原因,以前只能靠人肉发现。
   *
   * @param mode {@code auto}(默认:原生失败依次降级)、{@code native}(只用原生)、
   *             {@code mouse}(只用真实鼠标)、{@code js}(只用 JS 派发)
   */
  private static void clickWithMode(Locator locator, String mode, ActionOutcome outcome, Runnable nativeAction) {
    CommandControl.checkpoint("locating");
    if (locator.count() == 0) { throw new PlaywrightException("[ELEMENT_NOT_FOUND] Target disappeared before click"); }
    String resolved = normalizeMode(mode);
    outcome.extra.set("requestedMode", resolved).set("coordinateSystem", "main-frame CSS pixels");
    boolean covered = recordBlocker(locator, outcome);
    if (scriptAction() && covered && ("js".equals(resolved) || "mouse".equals(resolved))) {
      throw ActionProbe.obscured(outcome.blocker);
    }
    if ("js".equals(resolved)) {
      jsClick(locator);
      outcome.mode = "js";
      outcome.record();
      return;
    }
    if ("mouse".equals(resolved)) {
      if (!mouseClick(locator)) {
        throw new PlaywrightException("mouse 模式失败:拿不到元素盒子(元素可能不可见或已从页面移除)");
      }
      outcome.mode = "mouse";
      outcome.record();
      return;
    }
    try {
      CommandControl.checkpoint("action");
      nativeAction.run();
      outcome.mode = "native";
    } catch (PlaywrightException nativeFailure) {
      String raw = nativeFailure.getMessage();
      if (ActionError.isSpuriousDispatch(raw) || raw == null || raw.startsWith("[ELEMENT_OBSCURED]")) {
        throw nativeFailure;
      }
      if ("ELEMENT_OBSCURED".equals(ActionError.code(raw))) {
        throw ActionProbe.obscured(ActionProbe.blocker(ActionProbe.hitTest(locator)));
      }
      // A timeout can also arrive after dispatch, while waiting for navigation.
      if (scriptAction() || !"auto".equals(resolved) || raw.contains("performing click action") || ActionError.dispatched(raw)) {
        throw nativeFailure;
      }
      CommandControl.checkpoint("fallback");
      outcome.fallbackReason = briefMessage(nativeFailure.getMessage());
      if (covered || recordBlocker(locator, outcome)) {
        // 不穿透弹窗点击背景提交按钮；页面可能在原生操作等待期间新增遮挡层。
        outcome.extra.set("mouseSkipped", "target-covered");
        throw ActionProbe.obscured(outcome.blocker);
      } else if (mouseFallbackEnabled() && mouseClick(locator)) {
        outcome.mode = "mouse";
      } else if (jsFallbackEnabled()) {
        jsClick(locator);
        outcome.mode = "js";
      } else {
        throw nativeFailure;
      }
    }
    outcome.record();
  }

  /**
   * 真实鼠标点击:元素滚进视口后,取盒子中心派发浏览器真实事件
   *
   * <p>
   * 与 {@code locator.click} 的区别是**不做可操作性检查**(不判断遮挡/稳定/可接收事件),
   * 与 {@code JS_CLICK} 的区别是**事件是真的**。跳过检查 + 真实事件这个组合,正好覆盖
   * 「元素在、能点、但 Playwright 认为它不可操作」和「框架只认真实事件」两类场景。
   *
   * @return 是否成功派发(拿不到盒子就返回 false,交给下一档)
   */
  private static boolean mouseClick(Locator locator) {
    boolean dispatched = false;
    try {
      Locator target = locator.first();
      try {
        target.scrollIntoViewIfNeeded(new Locator.ScrollIntoViewIfNeededOptions().setTimeout(2_000));
      } catch (PlaywrightException ignored) {
        // 滚不动也继续:盒子可能本来就在视口里
      }
      BoundingBox box = target.boundingBox();
      if (box == null || box.width <= 0 || box.height <= 0) {
        return false;
      }
      CommandControl.checkpoint("mouse-dispatch");
      dispatched = true;
      target.page().mouse().click(box.x + box.width / 2, box.y + box.height / 2);
      return true;
    } catch (PlaywrightException e) {
      // The click may already have been delivered. Do not fall through to a JS click.
      if (dispatched || ActionError.isSpuriousDispatch(e.getMessage())) {
        throw e;
      }
      return false;
    }
  }

  /** 命中测试:目标被别的元素盖住时把「谁盖的」写进回执 */
  private static boolean recordBlocker(Locator locator, ActionOutcome outcome) {
    Map<?,?> probe = ActionProbe.hitTest(locator);
    if (probe == null) {
      return false;
    }
    outcome.blocker = ActionProbe.blocker(probe);
    outcome.extra.set("coveredBy", probe.get("hit")).set("coveredHint",
        "目标中心点上实际命中的是别的元素(常见:用户服务协议层、弹窗遮罩、叠起来的确认框),"
            + "auto 模式不会穿透遮挡层；调用 get_modals 检查 DOM 弹窗和 covers 候选遮罩（get_dialog 仅检查原生 alert/confirm），再定位目标");
    return true;
  }

  /** 点击失败时附一句「被谁挡住了」,失败信息里直接给出原因 */
  private static String blockerSuffix(Locator locator) {
    String blocker = ActionProbe.blocker(ActionProbe.hitTest(locator));
    return blocker == null ? "" : "；" + blocker + " intercepts pointer events";
  }

  private static void jsClick(Locator locator) {
    CommandControl.checkpoint("javascript-dispatch");
    locator.first().evaluate(JS_CLICK);
  }

  /** auto / native / mouse / js / dispatch / force 的归一化 */
  private static String normalizeMode(String mode) {
    if (mode == null || mode.isBlank()) {
      return "auto";
    }
    String value = mode.trim().toLowerCase(java.util.Locale.ROOT);
    if ("dispatch".equals(value) || "force".equals(value) || "js".equals(value) || "event".equals(value)) {
      return "js";
    }
    if ("mouse".equals(value) || "real".equals(value) || "coordinate".equals(value) || "coords".equals(value)) {
      return "mouse";
    }
    if ("native".equals(value) || "playwright".equals(value)) {
      return "native";
    }
    return "auto";
  }

  /** 输入方式归一化:auto / native(fill) / type / js */
  private static String normalizeInputMode(String mode) {
    if (mode == null || mode.isBlank()) {
      return "auto";
    }
    String value = mode.trim().toLowerCase(java.util.Locale.ROOT);
    if ("js".equals(value) || "setvalue".equals(value) || "set_value".equals(value)) {
      return "js";
    }
    if ("type".equals(value) || "press".equals(value)) {
      return "type";
    }
    if ("native".equals(value) || "fill".equals(value)) {
      return "native";
    }
    return "auto";
  }

  /**
   * 填一个输入框
   *
   * <p>
   * {@code auto}(默认)会先看元素可不可见:<b>能看见就用 Playwright 的真实输入</b>(会派发正常事件、
   * 进框架模型),看不见(分步表单里非当前步的字段、{@code display:none} 的 textarea)才退回 JS 设值,
   * 并在回执里明确写 {@code mode=js} 与 {@code committed=false}——这类值提交时可能是空的。
   */
  private static void fillWithMode(Locator locator, String value, String mode, ActionOutcome outcome) {
    String resolved = normalizeInputMode(mode);
    if ("js".equals(resolved)) {
      jsSetValue(locator, value);
      outcome.mode = "js";
      outcome.timeoutHint = JS_MODE_NOTE;
      outcome.record();
      return;
    }
    if ("type".equals(resolved)) {
      requireEditable(locator);
      locator.pressSequentially(value, new Locator.PressSequentiallyOptions().setTimeout(actionTimeoutMs()));
      outcome.mode = "type";
      outcome.record();
      return;
    }
    if ("native".equals(resolved)) {
      fillEditable(locator, value);
      outcome.mode = "fill";
      outcome.record();
      return;
    }
    if (isUsableForInput(locator)) {
      fillEditable(locator, value);
      outcome.mode = "fill";
    } else {
      jsSetValue(locator, value);
      outcome.mode = "js";
      outcome.timeoutHint = JS_MODE_NOTE;
    }
    outcome.record();
  }

  private static void jsSetValue(Locator locator, String value) {
    locator.first().evaluate(JS_SET_VALUE, value);
  }

  /** 元素是否「看得见、能真实输入」:隐藏或 0×0 的元素走 fill 会得到 ELEMENT_HIDDEN */
  private static boolean isUsableForInput(Locator locator) {
    try {
      if (locator.count() == 0) {
        return false;
      }
      Locator first = locator.first();
      if (!first.isVisible()) {
        return false;
      }
      BoundingBox box = first.boundingBox();
      return box != null && box.width > 0 && box.height > 0;
    } catch (PlaywrightException e) {
      return false;
    }
  }

  /** 输入类动作的公开实现:回执里带上 mode/committed,以及选择器解析摘要(matched/chosenIndex…) */
  private static RespBodyVo inputResult(ActionOutcome outcome) {
    Kv data = Kv.by("mode", outcome.mode).set("committed", !"js".equals(outcome.mode));
    if ("js".equals(outcome.mode)) {
      data.set("note", JS_MODE_NOTE);
    }
    // 选择器匹配到多个时的解析摘要必须带出来:否则调用方看到 ok:true 却不知道值落到了哪一份同名控件上
    data.set(outcome.extra);
    return RespBodyVo.ok(data);
  }

  // ==================== 点击回执与索引失效重试 ====================

  /** 动作前后探针:url、页签数、正文长度,用于观察变化，不能证明业务成功或失败 */
  private static Kv stateProbe(BrowserInstance inst) {
    return stateProbe(inst, null);
  }

  /**
   * 同上,但探针在指定的 frame 里取
   *
   * <p>
   * <b>为什么必须分 frame</b>:点 iframe 里的按钮时,顶层文档的 `body.innerText` 与 DOM 结构**一点都不会变**
   * (iframe 的内容不在顶层文档里),于是回执永远是 `changed:false` —— 动作明明生效了,却被报成「没变化」,
   * 这比不报还误导。所以动作目标在哪个 frame,探针就在哪个 frame 里取。
   *
   * @param frame 探针所在的 frame;null 表示顶层文档
   */
  /**
   * 便宜探针:只取「不用遍历 DOM 就能拿到」的那几个字段。
   *
   * <p>
   * {@link #stateProbe} 里真正贵的是那次整页遍历:{@code querySelectorAll('body *')} 逐元素取属性
   * 拼成数组、{@code JSON.stringify} 出一个几 MB 的字符串、再逐字符哈希。而一次动作的观察窗口
   * (最多 500ms,每 50ms 一拍)要做十几次探针,其中绝大多数只是在等 url / 页签 / 正文长度变化 ——
   * 那几拍根本不需要指纹。
   *
   * <p>
   * 字段集与 {@link #stateProbe} 保持一致(少了 fingerprint),所以 {@code probeChanged} 在便宜探针上
   * 只会比 url / tabCount / frameUrl / downloads,正好是「便宜就能看出来」的那几项。
   */
  static Kv stateProbeCheap(BrowserInstance inst, Frame frame) {
    Kv probe = new Kv();
    Frame target = frame;
    try {
      if (target == null) {
        target = inst.page.mainFrame();
      }
      probe.set("url", inst.page.url()).set("tabCount", pagesOf(inst).size());
      probe.set("downloads", countDownloadFiles());
      if (frame != null) {
        probe.set("frameUrl", safeFrameUrl(frame));
      }
    } catch (PlaywrightException e) {
      probe.set("probeError", briefMessage(e.getMessage()));
      return probe;
    }
    try {
      Object length = target.evaluate("() => (document.body ? document.body.innerText : '').length");
      if (length instanceof Number number) {
        probe.set("textLength", number.intValue());
      }
    } catch (PlaywrightException e) {
      // 与完整探针同一条理由:探针是取证,失败只如实记下,不能把已经生效的动作判成失败
      probe.set("probeError", briefMessage(e.getMessage()));
    }
    return probe;
  }

  // 包级可见是为了让 BrowserFrictionUpgradeTest 能直接构造「抛异常 + 页面已变」的输入组合
  static Kv stateProbe(BrowserInstance inst, Frame frame) {    Frame target = frame;
    Kv probe = new Kv();
    try {
      if (target == null) {
        target = inst.page.mainFrame();
      }
      probe.set("url", inst.page.url()).set("tabCount", pagesOf(inst).size());
      // 下载也是一次「页面确实发生了变化」:它反映在下载目录上,而不一定反映在 DOM 上
      probe.set("downloads", countDownloadFiles());
      if (frame != null) {
        // 一并记住 frame 自己的 URL:iframe 内部跳页时顶层 URL 不变,靠它才能看出变化
        probe.set("frameUrl", safeFrameUrl(frame));
      }
    } catch (PlaywrightException e) {
      // 下载/关标签/渲染进程崩溃时 url() 与 pages 也会抛。探针是**取证**,失败只如实记下来,
      // 不能让它冒出去把一次已经生效的动作判成失败。
      probe.set("probeError", briefMessage(e.getMessage()));
      return probe;
    }
    try {
      Object fingerprint = target.evaluate("""
          () => {
            const text = document.body ? document.body.innerText : '';
            const controls = Array.from(document.querySelectorAll('input,textarea,select')).map(e =>
              [e.type === 'password' ? '[redacted]' : e.value, e.checked, e.disabled, e.readOnly]);
            const structure = Array.from(document.querySelectorAll('body *'))
              .filter(e => !e.closest('#playwright-highlight-container'))
              .map(e => [e.tagName,e.className?.baseVal ?? e.className,e.getAttribute('style'),
                e.getAttribute('aria-expanded'),e.getAttribute('aria-selected'),e.hidden]);
            const source = JSON.stringify([text, controls, structure]);
            let hash = 2166136261;
            for (let i=0;i<source.length;i++) hash = Math.imul(hash ^ source.charCodeAt(i), 16777619);
            return {textLength:text.length, fingerprint:String(hash >>> 0)};
          }
          """);
      if (fingerprint instanceof Map)
        probe.putAll((Map) fingerprint);
    } catch (PlaywrightException e) {
      probe.set("probeError", briefMessage(e.getMessage()));
    }
    return probe;
  }

  private static boolean probeChanged(Kv before, Kv after) {
    return !java.util.Objects.equals(before.get("url"), after.get("url"))
        || !java.util.Objects.equals(before.get("tabCount"), after.get("tabCount"))
        || !java.util.Objects.equals(before.get("frameUrl"), after.get("frameUrl"))
        || !java.util.Objects.equals(before.get("downloads"), after.get("downloads"))
        || (before.containsKey("fingerprint") && after.containsKey("fingerprint")
            && !java.util.Objects.equals(before.get("fingerprint"), after.get("fingerprint")));
  }

  private static Kv observeAfter(Kv before, BrowserInstance inst, Frame frame) {
    // 第一拍就取完整探针:常见情形在这一拍就能看出变化,发现时机与以前一致。
    Kv after = stateProbe(inst, frame);
    long deadline = System.nanoTime() + 500_000_000L;
    boolean polledCheap = false;
    while (!probeChanged(before, after) && !after.containsKey("probeError") && System.nanoTime() < deadline) {
      // Pump Playwright events while waiting, allowing delayed popups and framework
      // updates to arrive.
      try {
        inst.page.waitForTimeout(50);
      } catch (PlaywrightException e) {
        // 页面/上下文正在消失(下载、关闭标签、渲染进程崩溃)时它会抛。这是**取证**失败而不是动作失败,
        // 记下来就收工 —— 绝不让它冒出去,把一次已经生效的点击判成失败(见 actionErrorOrEffect)。
        after.set("probeError", briefMessage(e.getMessage()));
        break;
      }
      // 中间这些拍只取便宜探针。它们的作用就是「等到 url/页签/正文长度出现变化」,
      // 而完整探针要遍历整页 DOM、拼几 MB 字符串再逐字符哈希 —— 一次动作的窗口里做十几次全是白做。
      after = stateProbeCheap(inst, frame);
      polledCheap = true;
    }
    if (polledCheap && !after.containsKey("probeError")) {
      // 便宜字段有结论之后(变了,或等满窗口)再补一次完整探针:指纹是唯一能看出
      // 「DOM 结构变了、但 url 与正文长度都没变」的手段,回执里必须留下它。
      //
      // 代价说清楚:纯 DOM 结构变化现在是在窗口末尾(约 500ms)才被认出来,而不是第一拍就认出。
      // 回执字段不变、结论不变,只是这一类变化的发现晚了几百毫秒 —— 换来的是整段轮询只付一次遍历的钱。
      after = stateProbe(inst, frame);
    }
    // 第二段:探针本身不可用时再多等一会儿重取。
    //
    // 什么算「不可用」有两种形态,本质是同一件事 —— 页面正处在导航/整页重建的中间态:
    //   ① probeError:evaluate 直接抛(上下文正在销毁、文档正在被替换);此时 **textLength 也是 0**,
    //      因为那个字段压根没取到,而不是「正文真的是空的」;
    //   ② 正文从中途变成 0:SPA(Vue 整页重建、micro-app 重新挂载)先清空 DOM 再重建。
    // 这两种情况下取到的探针**什么都不能说明**:比较指纹只会得到 changed=false,
    // elementFromPoint 会命中页头(于是 coveredBy 报出一个根本不存在的遮挡物)。
    //
    // 实测 B 站投稿页打开封面弹窗、点「立即投稿」都是形态 ①(回执里 observationComplete:false +
    // textLengthAfter:0 + coveredBy:div.header),而两次动作其实**都生效了**。当时没有任何提示说明
    // 「这次取证不可信」,于是那一堆字段被当成了结论。现在:先等页面回来再下结论,等不到就明说不可信。
    boolean probeWasUnusable = afterUnusable(before, after);
    if (probeWasUnusable) {
      long recovery = System.nanoTime() + BLANK_RECOVERY_NANOS;
      while (System.nanoTime() < recovery) {
        try {
          inst.page.waitForTimeout(100);
        } catch (PlaywrightException e) {
          after.set("probeError", briefMessage(e.getMessage()));
          break;
        }
        after = stateProbe(inst, frame);
        if (!afterUnusable(before, after)) {
          after.set("probeRecovered", true);
          break;
        }
      }
    }
    if (probeWasUnusable) {
      after.set("probeWasUnusable", true);
    }
    return after;
  }

  /** 这一次取到的探针能不能用:探针自己失败了(probeError),或者正文被清空成了 0 */
  private static boolean afterUnusable(Kv before, Kv after) {
    return after.containsKey("probeError") || bodyWentBlank(before, after);
  }

  /** 正文长度是不是「本来是有的,现在变成 0」——SPA 整页重建的独有形态 */
  private static boolean bodyWentBlank(Kv before, Kv after) {
    return asInt(before.get("textLength")) > 0 && asInt(after.get("textLength")) == 0;
  }

  private static int asInt(Object value) {
    return value instanceof Number ? ((Number) value).intValue() : 0;
  }

  /**
   * 动作回执
   *
   * <p>
   * 「点一下到底生效没有」光看 ok=true 判断不出来:实测点悬浮菜单项时命中的是纯文本节点,
   * 接口返回成功但页面毫无变化。这里把前后状态一起返回,changed 为 false 只说明观察窗口内尚未发现变化。
   */
  private static Kv receipt(Kv before, BrowserInstance inst) {
    return receipt(before, inst, null);
  }

  /** 同上,{@code frame} 非空时探针取在该 frame 里(见 {@link #stateProbe(BrowserInstance, Frame)}) */
  private static Kv receipt(Kv before, BrowserInstance inst, Frame frame) {
    return observeSafely(() -> receiptUnchecked(before, inst, frame));
  }

  /** Observation must never turn a completed action into a failed command. */
  static Kv observeSafely(java.util.function.Supplier<Kv> observation) {
    try {
      return observation.get();
    } catch (RuntimeException e) {
      return Kv.by("changed", null).set("changeStatus", "unknown")
          .set("observationComplete", false).set("probeTrustworthy", false)
          .set("observationError", briefMessage(e.getMessage()));
    }
  }

  private static Kv receiptUnchecked(Kv before, BrowserInstance inst, Frame frame) {
    Kv after = observeAfter(before, inst, frame);
    String urlBefore = String.valueOf(before.get("url"));
    String urlAfter = String.valueOf(after.get("url"));
    int tabBefore = asInt(before.get("tabCount"));
    int tabAfter = asInt(after.get("tabCount"));
    int lenBefore = asInt(before.get("textLength"));
    int lenAfter = asInt(after.get("textLength"));
    boolean changed = probeChanged(before, after);
    boolean probeWasUnusable = Boolean.TRUE.equals(after.getBoolean("probeWasUnusable"));
    boolean probeRecovered = Boolean.TRUE.equals(after.getBoolean("probeRecovered"));
    // 取证可信 = 基线探针没失败 + 结束探针没失败 + 中途没有出现「用不了的探针」(或者出现过但已经等到恢复)
    boolean observationComplete = !before.containsKey("probeError") && !after.containsKey("probeError")
        && (!probeWasUnusable || probeRecovered);
    Kv report = Kv.by("urlBefore", urlBefore).set("urlAfter", urlAfter).set("tabCountBefore", tabBefore)
        .set("tabCountAfter", tabAfter).set("textLengthBefore", lenBefore).set("textLengthAfter", lenAfter)
        .set("changed", changed).set("changeStatus", changed ? "observed" : "not_observed")
        .set("observationComplete", observationComplete)
        .set("probeTrustworthy", observationComplete)
        .set("observationWindowMs", 500);
    if (probeWasUnusable) {
      // 观察窗口内取到过「用不了的探针」:必须显式说出来,否则调用方会把 changed=false、
      // textLengthAfter=0 与 coveredBy 当成结论 —— 实测两次都是这么误判的。
      report.set("page_appears_blank", true).set("probeRecovered", probeRecovered)
          .set("probeNote", "观察窗口内页面正处在导航/整页重建的中间态(探针取不到 DOM,或正文被清空):"
              + (probeRecovered
                  ? "已等到页面恢复,下面的 changed 是恢复之后测的,可以采信"
                  : "等了 " + (BLANK_RECOVERY_NANOS / 1_000_000)
                      + " 毫秒仍没恢复 —— 这次的 changed=false 与 coveredBy **都是假象**,不可采信"));
      if (!probeRecovered && after.containsKey("probeError")) {
        report.set("probeError", after.get("probeError"));
      }
    }
    if (frame != null) {
      report.set("probedFrameUrl", after.get("frameUrl"));
    }
    return report;
  }

  /** 动作成功但页面毫无变化时,把 changed=false 和提示一起返回 */
  private static RespBodyVo okWithReceipt(Kv before, BrowserInstance inst, String action) {
    return okWithReceipt(before, inst, action, null);
  }

  /** extra 非空时并进回执(点击方式 mode、命中元素信息这类) */
  private static RespBodyVo okWithReceipt(Kv before, BrowserInstance inst, String action, Kv extra) {
    return okWithReceipt(before, inst, action, extra, null);
  }

  /** frame 非空时探针取在该 frame 里(点 iframe 里的元素时必传,否则 changed 永远是 false) */
  private static RespBodyVo okWithReceipt(Kv before, BrowserInstance inst, String action, Kv extra, Frame frame) {
    Kv report = receipt(before, inst, frame);
    if (extra != null) {
      report.set(extra);
    }
    boolean changed = Boolean.TRUE.equals(report.getBoolean("changed"));
    // probeTrustworthy 由 receipt 统一给出:探针取到过「用不了的中间态」且没等到恢复时为 false
    boolean probeTrustworthy = !Boolean.FALSE.equals(report.getBoolean("probeTrustworthy"));
    // effective 是给智能体用的机器可读结论:动作发出去了,但观察窗口内页面没动 = 不保证生效
    report.set("actionStatus", "completed").set("retrySafe", false);
    report.set("effective", probeTrustworthy ? changed : null);
    if (!probeTrustworthy) {
      report.set("changeStatus", "unknown");
    }
    if (!probeTrustworthy) {
      // 取证不可信时**盖掉**通用提示与遮挡提示:这时候的 changed / coveredBy 都是假象
      // (实测 B 站点分区报了一个根本不存在的 div.header 遮挡,而那次点击其实生效了)。
      report.set("hint", action + " 已执行，但这次**取证不可信**：观察窗口内页面正处在导航/整页重渲染的中间态，"
          + "探针取不到 DOM。changed=false 与 coveredBy 都不可采信 —— "
          + "请等几秒重新 get_browser_state 看真实结果，不要据此重复点击、也不必急着重取元素快照");
    } else {
      if (!changed && !report.containsKey("hint")) {
        report.set("hint", action + " 已执行，但观察窗口内尚未发现变化；不代表点击失败，请等待目标条件或读取新状态");
      }
      // coveredBy 只在探针可信时才当结论:正文被清空时元素命中测试命中的往往是页头之类的残留节点,
      // 报出来的「遮挡物」根本不存在。
      if (!changed && report.containsKey("coveredBy")) {
        report.set("hint", action + " 已执行但页面没变化，且目标中心点上命中的是别的元素——很可能被遮挡物吃掉了(见 coveredBy)");
      }
    }
    return RespBodyVo.ok(report);
  }

  /**
   * 动作抛了异常、但页面其实已经变了的时候,**不要**把它报成失败
   *
   * <p>
   * <b>为什么需要它</b>:实测在企业微信后台点「下载合同」,以及点 Chrome 内置 PDF 查看器工具栏上的
   * 「下载」时,{@code locator.click(...)} 抛 {@code Object doesn't exist: response@…}、
   * {@code page.mouse().click(...)} 抛 {@code Object doesn't exist: artifact@…}
   * ——而**文件确实已经落了盘**。老写法把整条命令回成 {@code ok:false},调用方看到失败就会重试,
   * 而重试的代价是**重复下载 / 重复提交**,比报错本身危险得多。
   *
   * <p>
   * 所以这里统一改成:动作抛异常时**先取一次回执**,页面确实变了(URL / 页签数 / DOM 指纹有变化)
   * 就回 {@code ok:true} + {@code data.warning},把原始异常原样放进 {@code data.actionError} 供追查;
   * 页面确实没变才照旧失败。
   *
   * @param action          动作名,写进提示语
   * @param before          动作前的状态探针(见 {@link #stateProbe})
   * @param frame           探针要取在哪个 frame;null 表示主 frame
   * @param error           底层抛出的异常
   * @param fallbackFailure 页面也没变时用的失败信息(调用方已经拼好的那句)
   */
  // 包级可见是为了让 BrowserFrictionUpgradeTest 直接固定这条契约:真实触发条件(浏览器内置 PDF 查看器
  // 的下载按钮)没法在 fixture 页面里复现,只能对「抛异常 + 页面已变」这个输入组合做断言。
  static RespBodyVo actionErrorOrEffect(String action, Kv before, BrowserInstance inst, Frame frame,
      PlaywrightException error, String fallbackFailure) {
    if (before == null) {
      return RespBodyVo.fail(fallbackFailure);
    }
    String detail = briefMessage(error.getMessage());
    // **只对「句柄已失效」这一族放宽**。Playwright 在服务端对象已经没了的时候抛
    // `Object doesn't exist: artifact@… / response@…`:实测点下载类按钮正是这一族(浏览器接管了那次点击,
    // 并把相关句柄释放掉)。而超时 / 元素不稳定这类异常是「动作根本没做完」,**绝不能**放宽 ——
    // 实测一条回归用例抓到了这个区别:一直在动的元素会持续改变 DOM 指纹,只看「页面变了」就判成功的话,
    // 原生点击超时会被误判成点击成功(见 BrowserInspectionUpgradeTest#movingElementFallsBackToRealMouse)。
    if (detail == null || !detail.toLowerCase(java.util.Locale.ROOT).contains(HANDLE_GONE)) {
      return RespBodyVo.fail(fallbackFailure);
    }
    Kv report = receipt(before, inst, frame);
    report.set("actionStatus", "unknown").set("retrySafe", false).set("actionError", detail);
    if (!Boolean.TRUE.equals(report.getBoolean("changed"))
        || Boolean.FALSE.equals(report.getBoolean("probeTrustworthy"))) {
      report.set("effective", null).set("hint", "动作结果未知，可能已经执行。请先只读确认业务结果，不要自动重复提交。");
      RespBodyVo failed = RespBodyVo.fail(fallbackFailure);
      failed.setData(report);
      return failed;
    }
    // 有下载发生是最硬的正向证据(下载不一定改变 DOM),把它单独标出来。
    // -1 表示目录读不到 = 未知,这时**不敢**当证据用
    int downloadsBefore = asInt(before.get("downloads"));
    int downloadsNow = countDownloadFiles();
    boolean downloaded = downloadsBefore >= 0 && downloadsNow > downloadsBefore;
    report.set("effective", true).set("actionError", detail).set("changedByActionError", true)
        .set("downloadsStarted", downloaded).set("downloads", downloadsNow);
    report.set("warning", action + " 的底层调用抛了异常（" + detail + "），但"
        + (downloaded ? "下载目录里多出了文件" : "页面已经发生变化")
        + "：动作很可能已经生效。请先读取页面状态确认，不要直接重试"
        + "（重试可能造成重复下载 / 重复提交）。");
    return RespBodyVo.ok(report);
  }

  /**
   * 「对象句柄已经失效」这一族异常的特征串
   *
   * <p>见 {@link #actionErrorOrEffect}:只有这一族才可能是「动作已生效、事后取证时对象没了」。
   */
  private static final String HANDLE_GONE = "object doesn't exist";

  /**
   * 按索引动作,带索引失效重试(见下面的七参重载)
   */
  private RespBodyVo indexAction(BrowserInstance inst, int index, String action, String fallbackSelector,
      Consumer<Locator> consumer, boolean withReceipt) {
    return indexAction(inst, index, action, fallbackSelector, consumer, withReceipt, null);
  }

  /**
   * 按索引动作,带索引失效重试
   *
   * <p>
   * 索引来自最近一次 get_browser_state 的 xpath。Vue/React 一重渲染(悬浮菜单尤其明显), xpath
   * 指向的节点就没了,原来只能报「元素不存在或页面已变化」。这里失败后做两级补救: 先等 300ms 用同一个 xpath
   * 重试(动画或异步渲染的抖动),再重取一次临时快照,按 「同 tag + 同文本且全页唯一」把元素找回来。都失败就照旧报错,不会乱点别的元素。
   *
   * <p>
   * 补救用的临时快照不覆盖 inst.domState,避免索引悄悄漂移。
   *
   * @param extra 并进成功回执的附加信息(例如这次点击的 {@code mode});闭包可以在动作过程中往里写,
   *              回执是在动作之后组装的
   */
  private RespBodyVo indexAction(BrowserInstance inst, int index, String action, String fallbackSelector,
      Consumer<Locator> consumer, boolean withReceipt, Kv extra) {
    Locator locator = resolveIndex(inst, index, fallbackSelector);
    if (locator == null) {
      return RespBodyVo.fail(action + " 索引越界: " + index + indexHint(inst));
    }
    // 命中元素的信息一起带回去:拿到 changed=false 之后,「这次到底点中了什么」是唯一的下一步线索。
    // click_element_by_text 一直是这么做的,这里把它推广到按索引的动作
    Kv hit = describe(locator, "index=" + index);
    if (hit != null) {
      if (extra == null) {
        extra = new Kv();
      }
      extra.set("hit", hit);
    }
    // 目标在哪个 frame,探针就在哪个 frame 里取:否则点 iframe 里的元素永远是 changed:false
    Frame probeFrame = frameForIndex(inst, inst.domState, index);
    Kv before = withReceipt ? stateProbe(inst, probeFrame) : null;
    PlaywrightException failure;
    try {
      consumer.accept(locator);
      return withReceipt ? okWithReceipt(before, inst, action, extra, probeFrame) : RespBodyVo.ok(extra);
    } catch (PlaywrightException e) {
      failure = e;
    }
    // Never replay a click to find out what happened.
    if (scriptAction() || action.contains("click") || ActionError.dispatched(String.valueOf(failure.getMessage()))) {
      return actionErrorOrEffect(action, before, inst, probeFrame, failure, actionFailure(action, failure) + " (index=" + index + ")");
    }
    sleepQuietly(300);
    try {
      consumer.accept(locator);
      return withReceipt ? okWithReceipt(before, inst, action, extra, probeFrame) : RespBodyVo.ok(extra);
    } catch (PlaywrightException e) {
      failure = e;
    }
    Locator recovered = recoverByIdentity(inst, index);
    if (recovered != null) {
      try {
        consumer.accept(recovered);
        return withReceipt ? okWithReceipt(before, inst, action, extra, probeFrame) : RespBodyVo.ok(extra);
      } catch (PlaywrightException e) {
        failure = e;
      }
    }
    // 失败信息里也带上快照来历:是索引过期、还是元素真的不可操作,这两件事的下一步完全不同
    String failureMessage = actionFailure(action, failure) + "（" + snapshotSuffix(inst) + "）";
    // 抛异常 ≠ 没生效:点下载类按钮时底层会抛 object-does-not-exist,而动作其实已经落地(见 actionErrorOrEffect)
    return actionErrorOrEffect(action, before, inst, probeFrame, failure, failureMessage);
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * 按「同 tag + 同文本」在重取的临时快照里找回元素
   *
   * <p>
   * 只有全页唯一匹配才返回;匹配到多个或一个都没有时返回 null,宁可失败也不猜。
   */
  private Locator recoverByIdentity(BrowserInstance inst, int index) {
    DOMState snapshot = inst.domState;
    if (snapshot == null) {
      return null;
    }
    DOMElementNode old = snapshot.getSelectorMap().get(index);
    if (old == null) {
      return null;
    }
    String text = old.getAllTextTillNextClickableElement(-1);
    if (text == null || text.isEmpty()) {
      return null;
    }
    DOMState fresh;
    try {
      fresh = DomService.getClickableElements(inst.page, false, -1, 0);
    } catch (PlaywrightException e) {
      return null;
    }
    List<String> matches = new ArrayList<>();
    for (DOMElementNode node : fresh.getSelectorMap().values()) {
      if (!old.getTagName().equals(node.getTagName())) {
        continue;
      }
      if (text.equals(node.getAllTextTillNextClickableElement(-1))) {
        matches.add(node.getXpath());
      }
    }
    if (matches.size() != 1) {
      return null;
    }
    return inst.page.locator("xpath=/" + matches.get(0)).first();
  }

  private static double timeoutMillis(Double seconds) {
    CommandControl.checkpoint("waiting");
    return seconds == null ? DEFAULT_WAIT_TIMEOUT_MS : seconds * 1_000;
  }

  private static MouseButton mouseButton(String button) {
    if ("right".equalsIgnoreCase(button)) {
      return MouseButton.RIGHT;
    }
    if ("middle".equalsIgnoreCase(button)) {
      return MouseButton.MIDDLE;
    }
    return MouseButton.LEFT;
  }

  private static String defaultPdfPath() {
    return Paths.get(System.getProperty("user.home"), "Downloads", "broswer", "page-" + SnowflakeIdUtils.id() + ".pdf")
        .toString();
  }

  /** 截图/PDF 落盘前先建目录 */
  private static void ensureParent(String path) {
    Path parent = Paths.get(path).toAbsolutePath().getParent();
    if (parent == null) {
      return;
    }
    try {
      Files.createDirectories(parent);
    } catch (IOException e) {
      log.warn("创建目录失败:{}", parent);
    }
  }

  public Page currentPage(Long id) {
    BrowserInstance inst = INSTANCES.get(id);
    return inst.page;
  }

  /** 新增 go_to_url （功能同 navigate，但单独接口） */
  public RespBodyVo goToUrl(Long browserId, String url) {
    return goToUrl(browserId, url, null, null);
  }

  public RespBodyVo goToUrl(Long browserId, String url, String waitUntil, Integer timeoutMs) {
    WaitUntilState stage = NavigationValidator.stage(waitUntil);
    NavigationValidator.timeout(timeoutMs);
    return withInstance(browserId, inst -> {
      try {
        Page.NavigateOptions options = new Page.NavigateOptions().setWaitUntil(stage);
        if (timeoutMs != null) {
          options.setTimeout(timeoutMs);
        }
        Response rsp = inst.page.navigate(url, options);
        Kv landed = Kv.by("status", rsp == null ? 0 : rsp.status())
            .set("url", inst.page.url()).set("waitUntil", stage.name().toLowerCase(java.util.Locale.ROOT));
        Kv challenge = detectBotChallenge(inst.page, isHeadless(inst));
        if (challenge != null) {
          landed.set("challenge", challenge).set("warning", challenge.getStr("message"));
        }
        return RespBodyVo.ok(landed);
      } catch (PlaywrightException e) {
        // 伪故障兜底:这条异常可能只是事件泵投递过来的(见 ActionError#SPURIOUS_DISPATCH),
        // 而导航**其实已经成功**。实测 go_to_url 连试 3 次都报 Object doesn't exist: response@…,
        // 随后 get_url 读到的正是目标地址 —— 报成失败会直接误导调用方去排查「为什么打不开」。
        // 幂等导航的答案在地址栏里,读一次就能定论,不必猜。
        if (ActionError.isSpuriousDispatch(e.getMessage()) && landedOn(inst, url)) {
          return RespBodyVo.ok(Kv.by("status", 200).set("url", safeUrl(inst))
              .set("warning", "这次导航的底部调用抛了 Playwright 事件分发的伪故障"
                  + "(Object doesn't exist,与本次命令无关),但地址栏**已经是目标地址**,按成功处理")
              .set("spuriousDispatch", true));
        }
        // 网络层失败:报成 ACTION_TIMEOUT 会把调用方带向「元素/选择器」这条完全错误的路。
        // 真正该说的是「Chrome 停在他自己的网络错误页上,这一页没有任何内容可读」(见 networkFailureReceipt)
        RespBodyVo networkFailure = networkFailureReceipt(inst, url, e);
        if (networkFailure != null) {
          return networkFailure;
        }
        return RespBodyVo.fail("go_to_url 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  /**
   * Signs of a bot check that stands in front of the real page, such as Cloudflare's "Just a
   * moment..." interstitial. Matches the interstitial's own markers, not a site that merely embeds
   * a Turnstile widget in a form, so a login page with a captcha field is not reported.
   */
  private static final String BOT_CHALLENGE_PROBE_JS = """
      () => {
        const title = (document.title || '').trim();
        const body = (document.body && document.body.innerText || '').slice(0, 2000);
        const marker = document.querySelector('#challenge-form, #challenge-running, #challenge-stage, '
          + '#cf-challenge-running, .cf-browser-verification, script[src*="/cdn-cgi/challenge-platform/"]');
        const titled = /^just a moment/i.test(title) || /attention required! \\| cloudflare/i.test(title);
        const worded = /performing security verification|verify you are human|checking your browser before accessing/i.test(body);
        if (!marker && !titled && !worded) return null;
        return { vendor: 'cloudflare', title: title, marker: marker ? (marker.id || marker.tagName.toLowerCase()) : null };
      }
      """;

  /**
   * The bot check the page shows instead of its content, or null. Read-only; anything unreadable
   * counts as no challenge, since this only adds advice to a receipt.
   */
  static Kv detectBotChallenge(Page page, boolean headless) {
    if (page == null) {
      return null;
    }
    try {
      Object raw = page.evaluate(BOT_CHALLENGE_PROBE_JS);
      if (!(raw instanceof Map<?, ?> found)) {
        return null;
      }
      return Kv.by("errorCode", ActionError.BOT_CHALLENGE).set("vendor", found.get("vendor"))
          .set("title", found.get("title")).set("marker", found.get("marker"))
          .set("headless", headless)
          .set("message", "[" + ActionError.BOT_CHALLENGE + "] The page is a Cloudflare bot check, not the site's content. "
              + (headless
                  ? "Headless browsers are usually held here: start a headed browser with a new task id (start --display :1"
                      + " on a machine without a monitor) and open the page there."
                  : "A headed browser usually passes it within seconds: wait for the title to change with"
                      + " wait_for_function, and if it stays, ask the user to pass it with request_human_input.")
              + " Do not click the check repeatedly or reload in a loop.");
    } catch (PlaywrightException e) {
      return null;
    }
  }

  /** Chrome 自己的网络错误页用的地址前缀(页面内容就是那几行「无法访问此网站」) */
  private static final String CHROME_ERROR_SCHEME = "chrome-error://";

  /**
   * 导航失败后,还要不要再探一次「页面是不是 Chrome 的网络错误页」
   *
   * <p>
   * 为什么要探几次:实测(2026-10-01,TUN 抖动导致的 {@code ERR_NETWORK_CHANGED})失败**那一刻**地址栏
   * 还是 {@code about:blank},错误页晚一拍才提交 —— 只探一次会漏掉,而漏掉的代价就是又回到
   * 「Timeout 30000ms exceeded」这种毫无方向的提示。这里只在导航**已经失败**之后才付出这点等待。
   */
  private static final int CHROME_ERROR_PROBE_ATTEMPTS = 4;

  /** 两次探测之间的间隔(毫秒):4 次 × 400ms,最多多等 1.2 秒 */
  private static final long CHROME_ERROR_PROBE_INTERVAL_MS = 400;

  /**
   * 只在 Chrome 自己的错误页上才成立的错误码来源
   *
   * <p>
   * {@code #main-frame-error} 是 Chrome 错误页的根节点,普通页面几乎不可能有这个 id —— 用它把
   * 「从正文里扫 {@code ERR_xxx}」限制在错误页上,免得给一张正常页面(正文里恰好写了某个 ERR 常量)
   * 误判成网络故障。读不到具体码也没关系:地址以 {@code chrome-error://} 开头本身就是证据。
   */
  private static final String CHROME_ERROR_PAGE_PROBE_JS = """
      () => {
        const root = document.querySelector('#main-frame-error');
        const codeNode = document.querySelector('.error-code');
        if (!root && !codeNode) return '';
        const scope = codeNode || root;
        const text = scope.innerText || scope.textContent || '';
        const match = text.match(/ERR_[A-Z_]+/);
        return match ? match[0] : '';
      }
      """;

  /**
   * 导航失败之后探测到的「Chrome 自己的网络错误页」
   */
  static final class ChromeNetworkFailure {
    /** Chrome 的错误码(例如 {@code ERR_NETWORK_CHANGED});页面上读不到具体码时为 {@code null} */
    final String netError;

    /** 错误页自己的地址,通常是 {@code chrome-error://chromewebdata/} */
    final String pageUrl;

    ChromeNetworkFailure(String netError, String pageUrl) {
      this.netError = netError;
      this.pageUrl = pageUrl;
    }
  }

  /**
   * 这一次导航失败,是不是「Chrome 停在自己的网络错误页上」
   *
   * <p>
   * 两条判据:页面地址已经是 {@code chrome-error://},或者页面上能读到 Chrome 自己渲染的
   * {@code ERR_xxx}。都拿不到就返回 {@code null}(调用方照旧报原来的错)。
   *
   * <p>只读、无副作用,而且**任何取不到都只是「没探到」** —— 它只是附加信息,不能把一条失败回执
   * 变成异常。包级可见是为了让单测直接对着一个真实的错误页问一次。
   */
  static ChromeNetworkFailure detectChromeNetworkFailure(Page page) {
    if (page == null) {
      return null;
    }
    String pageUrl = null;
    try {
      pageUrl = page.url();
    } catch (PlaywrightException ignored) {
      // 读不到地址就只看 DOM
    }
    boolean errorPageUrl = pageUrl != null && pageUrl.startsWith(CHROME_ERROR_SCHEME);
    String netError = null;
    try {
      Object raw = page.evaluate(CHROME_ERROR_PAGE_PROBE_JS);
      if (raw instanceof String) {
        Matcher match = Pattern.compile("ERR_[A-Z_]+").matcher((String) raw);
        if (match.find()) {
          netError = match.group();
        }
      }
    } catch (PlaywrightException ignored) {
      // 错误页的 DOM 也可能读不到(上下文正在重建),那就只剩地址这一条判据
    }
    return netError != null || errorPageUrl ? new ChromeNetworkFailure(netError, pageUrl) : null;
  }

  /**
   * 在最多 {@link #CHROME_ERROR_PROBE_ATTEMPTS} 次探测里等错误页出现
   *
   * <p>页面已经是一张**正常**页面时就立刻收手:那种情况下导航失败是别的原因(例如某个子资源拖着
   * {@code load} 没结束),再等下去没有意义。
   */
  private static ChromeNetworkFailure awaitChromeNetworkFailure(BrowserInstance inst) {
    for (int attempt = 1; attempt <= CHROME_ERROR_PROBE_ATTEMPTS; attempt++) {
      ChromeNetworkFailure found = detectChromeNetworkFailure(inst.page);
      if (found != null) {
        return found;
      }
      String current = safeUrl(inst);
      boolean stillCouldBeAnErrorPage = current == null || current.isEmpty() || "about:blank".equals(current)
          || current.startsWith(CHROME_ERROR_SCHEME);
      if (!stillCouldBeAnErrorPage) {
        return null;
      }
      if (attempt < CHROME_ERROR_PROBE_ATTEMPTS) {
        sleepQuietly(CHROME_ERROR_PROBE_INTERVAL_MS);
      }
    }
    return null;
  }

  /**
   * 导航失败时,如果确认是 Chrome 的网络错误页,就给一条**有方向**的失败回执
   *
   * <p>
   * 背景见 {@link ActionError#NETWORK_ERROR}:老回执只有一句 {@code Timeout 30000ms exceeded} +
   * {@code errorCode:ACTION_TIMEOUT},而调用方(尤其是看不到画面的 agent)只能从这句里去猜,
   * 于是去查选择器、去重复导航。真相是这一页**根本没有内容**。
   *
   * @return 命中网络错误页时返回失败回执;不是网络错误页就返回 {@code null},由调用方报原来的错
   */
  private static RespBodyVo networkFailureReceipt(BrowserInstance inst, String url, PlaywrightException cause) {
    String netError = ActionError.netErrorFromMessage(cause.getMessage());
    String pageUrl = null;
    if (netError != null) {
      // 快路:Playwright 自己就把 net::ERR_xxx 写在异常里了,不必再去页面上找
      pageUrl = safeUrl(inst);
      if (pageUrl != null && !pageUrl.startsWith(CHROME_ERROR_SCHEME)) {
        pageUrl = null;
      }
    } else {
      // 慢路:异常只是一句 Timeout,真相在页面上(错误页可能晚一拍才提交)
      ChromeNetworkFailure probe = awaitChromeNetworkFailure(inst);
      if (probe != null) {
        netError = probe.netError;
        pageUrl = probe.pageUrl;
      }
    }
    if (netError == null && pageUrl == null) {
      return null;
    }
    Kv data = Kv.by("errorCode", ActionError.NETWORK_ERROR)
        .set("retryable", true)
        .set("retryAfterMs", ActionError.retryAfterMs(ActionError.NETWORK_ERROR))
        .set("networkErrorPage", true)
        .set("urlRequested", url);
    if (netError != null) {
      data.set("netError", netError);
    }
    if (pageUrl != null) {
      data.set("errorPageUrl", pageUrl);
    }
    data.set("hint", "Chrome 没打开这个地址,停下来的是它自己的网络错误页(页面上只有「无法访问此网站」那几行):"
        + "先去确认本机代理 / VPN 的状态,再重发;不要在这一页上找元素或换选择器");
    RespBodyVo response = RespBodyVo.fail(ActionError.describeNetworkError("go_to_url", netError));
    response.setData(data);
    return response;
  }

  /**
   * 页面是不是已经落在目标地址上
   *
   * <p>幂等导航专用的判据:比较主机与路径(忽略 query / hash 里的会话参数),两边都规范化到末尾无斜杠。
   * 只看「主机相同」太松(同站不同页会误判成功),做完整字符串比较又太紧(站点会自动补 {@code ?vd_source=…}
   * 这类参数)。
   */
  private static boolean landedOn(BrowserInstance inst, String url) {
    return sameLocation(url, safeUrl(inst));
  }

  /**
   * 两个地址是不是「同一个位置」(纯函数,便于单测)
   *
   * <p>规则:去掉末尾斜杠后完全相同算到达;否则再去掉 {@code ?query} 与 {@code #fragment} 后比较。
   * 站点自动追加会话参数(实测 B 站会补 {@code ?vd_source=…})不该被当成「没跳过去」。
   *
   * <p><b>协议(http/https)不算差别</b>。这一条是实测踩出来的:国内政府网站几乎都是 **http 自动跳
   * https**,而调用方照着文档写的是 {@code http://…}。此时地址栏已经是目标站点,只是协议被站点自己换掉了,
   * 若把协议算进差异,「伪故障 + 其实已经到达」这条兜底就永远不生效 —— 实测 {@code go_to_url} 连试 3 次
   * 都报伪故障失败,而 {@code get_url} 读到的正是 {@code https://www.minquan.gov.cn/},调用方只能自己
   * 再查一次地址栏才知道真相。协议对「到达没到达」没有意义(能被换掉说明服务端在管这件事),
   * 主机与路径才是。
   */
  static boolean sameLocation(String want, String have) {
    if (want == null || have == null) {
      return false;
    }
    String a = stripTrailingSlash(want.trim());
    String b = stripTrailingSlash(have.trim());
    if (a.equals(b)) {
      return true;
    }
    String bareA = stripQuery(a);
    String bareB = stripQuery(b);
    if (!bareA.isEmpty() && bareA.equals(bareB)) {
      return true;
    }
    String hostA = stripScheme(bareA);
    String hostB = stripScheme(bareB);
    return !hostA.isEmpty() && hostA.equals(hostB);
  }

  /** 去掉协议前缀(http:// 、https:// 、file:// 等),只留「主机 + 路径」 */
  private static String stripScheme(String value) {
    int scheme = value.indexOf("://");
    return scheme < 0 ? value : value.substring(scheme + 3);
  }

  private static String stripQuery(String value) {
    int cut = value.length();
    int q = value.indexOf('?');
    int h = value.indexOf('#');
    if (q >= 0) {
      cut = Math.min(cut, q);
    }
    if (h >= 0) {
      cut = Math.min(cut, h);
    }
    return stripTrailingSlash(value.substring(0, cut));
  }

  private static String stripTrailingSlash(String value) {
    String out = value;
    while (out.endsWith("/") && out.length() > 1) {
      out = out.substring(0, out.length() - 1);
    }
    return out;
  }

  /** 读当前地址;页面正在导航/关闭时读不到,返回 null(取证失败不影响结论) */
  private static String safeUrl(BrowserInstance inst) {
    try {
      return inst.page.url();
    } catch (PlaywrightException e) {
      return null;
    }
  }

  /**
   * 后退一页
   *
   * <p>
   * goBack() 返回 null 只表示目标页没有 HTTP 响应(例如 about:blank),并不代表后退失败, 因此这里用 URL
   * 是否变化来判断。
   */
  public RespBodyVo goBack(Long browserId) {
    return withInstance(browserId, inst -> {
      String before = inst.page.url();
      Response rsp;
      try {
        rsp = inst.page.goBack();
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("go_back 失败：" + briefMessage(e.getMessage()));
      }
      String after = inst.page.url();
      if (after.equals(before)) {
        return RespBodyVo.fail("无法后退：没有可用历史记录");
      }
      return RespBodyVo.ok(Kv.by("status", rsp == null ? 0 : rsp.status()).set("url", after));
    });
  }

  /**
   * 固定等待若干秒
   *
   * <p>
   * 方法名不叫 wait:Object.wait 会抢走重载解析,调用处只能写成 this.wait 才不歧义。
   */
  public RespBodyVo waitSeconds(Long browserId, Integer seconds) {
    if (!INSTANCES.containsKey(browserId)) {
      return notFound(browserId);
    }
    if (seconds == null || seconds <= 0) {
      return RespBodyVo.fail("wait 的 seconds 必须是正整数");
    }
    try {
      Thread.sleep(seconds * 1_000L);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return RespBodyVo.fail("等待被中断");
    }
    return RespBodyVo.ok();
  }

  public RespBodyVo clickElementByIndex(Long browserId, int index) {
    return clickElementByIndex(browserId, index, null, null);
  }

  /**
   * 按索引点击
   *
   * @param mode      {@code auto}(默认)/{@code native}/{@code js},见 {@link #clickWithMode}
   * @param timeoutMs 按次覆盖超时(毫秒),不传用 {@code browser.action.timeoutMs}
   */
  public RespBodyVo clickElementByIndex(Long browserId, int index, String mode, Integer timeoutMs) {
    return withInstance(browserId, "没有找到对应的浏览器实例：" + browserId, inst -> {
      ActionOutcome outcome = new ActionOutcome();
      return indexAction(inst, index, "click_element_by_index", CLICKABLE_SELECTOR,
          (locator) -> clickWithMode(locator, mode, outcome, () -> nativeClick(locator,timeoutMs)), true,
          outcome.extra);
    });
  }

  public int tabCount(Long browserId) {
    BrowserInstance inst = INSTANCES.get(browserId);
    if (inst == null) {
      return -1;
    }
    try {
      return pagesOf(inst).size();
    } catch (PlaywrightException e) {
      return -1;
    }
  }

  /** Observe commits on the original tab only, including reloads and delayed navigation. */
  static final class NavigationWatch implements AutoCloseable {
    private final Page source;
    private volatile boolean committed;
    private final Consumer<Frame> listener;

    NavigationWatch(Page page) {
      source = page;
      listener = frame -> { if (frame == source.mainFrame()) { committed = true; } };
      source.onFrameNavigated(listener);
    }

    public void close() { source.offFrameNavigated(listener); }
  }

  /**
   * Looks for a tab opened by the click that just finished and makes it the current page.
   *
   * <p>A receipt that changed nothing is exactly when a caller is tempted to click again, while window.open after an
   * API call can take seconds. So an unchanged click always gets a short extra watch, and expectPopup waits longer.
   *
   * @return false only when neither an expected tab nor same-tab navigation appeared
   */
  boolean watchNewTab(Long browserId, int tabCountBefore, Kv data, boolean expect, Integer timeoutMs, NavigationWatch navigation) {
    BrowserInstance inst = INSTANCES.get(browserId);
    if (inst == null || inst.externalBrowser != null || tabCountBefore < 0) {
      return !expect;
    }
    boolean unchanged = Boolean.FALSE.equals(data.getBoolean("changed"));
    long window = timeoutMs != null ? timeoutMs : expect ? 10000 : unchanged ? 2500 : 0;
    long start = System.nanoTime();
    Page opened = awaitNewTab(inst, tabCountBefore, window, navigation);
    if (navigation != null && navigation.committed) {
      data.set("sameTabNavigated",true).set("urlAfter",safeUrl(navigation.source)).set("changed",true).set("changeStatus","observed");
      data.remove("hint");
      if (opened == null) {
        data.set("newTabOpened",false).set("popupWatchMs",(System.nanoTime()-start)/1_000_000);
        return true;
      }
    }
    if (opened != null) {
      describeNewTab(inst, opened, data);
      // The receipt was computed before the tab arrived; "nothing changed yet" is no longer true.
      if (unchanged) {
        data.set("changed", true);
        data.remove("hint");
      }
      return true;
    }
    if (expect || unchanged) {
      data.set("newTabOpened", false).set("popupWatchMs", window);
    }
    if (unchanged && !expect) {
      data.set("popupNote", "没有观察到页面变化或新页签，但新页签可能晚到：重复点击前先 get_tabs 或 wait_for_new_tab。");
      // 结构化的下一步建议:CLI 投影把它放进 nextStep,比夹在注释里更显眼,
      // 避免调用方在 2.5s 兜底窗口之后仍凭感觉重复点击
      data.set("nextStep", "wait_for_new_tab 或 get_tabs 确认弹窗是否晚到;确认未开才允许重复点击");
    }
    return !expect;
  }

  private static Page awaitNewTab(BrowserInstance inst, int tabCountBefore, long windowMs, NavigationWatch navigation) {
    long deadline = System.currentTimeMillis() + windowMs;
    while (true) {
      List<Page> pages = pagesOf(inst);
      if (pages.size() > tabCountBefore) {
        return pages.get(pages.size() - 1);
      }
      if (navigation != null && navigation.committed) {
        // Give a concurrent window.open a short chance to deliver its page event; never click again.
        deadline = Math.min(deadline, System.currentTimeMillis() + 200);
      }
      if (System.currentTimeMillis() >= deadline) {
        return null;
      }
      pumpEvents(inst);
    }
  }

  /** Playwright Java delivers popup events only during its own calls, so a plain sleep would never see one. */
  private static void pumpEvents(BrowserInstance inst) {
    try {
      inst.page.waitForTimeout(50);
    } catch (PlaywrightException | NullPointerException e) {
      sleepQuietly(50);
    }
  }

  private void describeNewTab(BrowserInstance inst, Page opened, Kv data) {
    inst.page = opened;
    // 快照是按页签拍的:弹窗页生效后旧页签的索引必须作废,否则点击回执带出 newTab 后
    // 直接 get_interactive_map 读到的还是旧页签的快照(与 switchTab 的失效逻辑一致)
    inst.domState = null;
    inst.snapshotInvalidated = true;
    activate(opened);
    try {
      opened.waitForLoadState(LoadState.DOMCONTENTLOADED,
          new Page.WaitForLoadStateOptions().setTimeout(INDEX_ACTION_TIMEOUT_MS));
    } catch (PlaywrightException e) {
      log.debug("新页签等待加载超时:{}", briefMessage(e.getMessage()));
    }
    String title = "";
    try {
      title = opened.title();
    } catch (PlaywrightException e) {
      log.debug("读取新页签标题失败:{}", briefMessage(e.getMessage()));
    }
    data.set("newTabOpened", true).set("newTab", Kv.by("index", pagesOf(inst).indexOf(opened))
        .set("url", safeUrl(opened)).set("title", title));
  }

  /** Waits for a late tab; baseline defaults to the current tab count, so pass it when the click already happened. */
  public RespBodyVo waitForNewTab(Long browserId, Integer baseline, Double timeoutSeconds) {
    return withInstance(browserId, inst -> {
      int before = baseline != null ? baseline : pagesOf(inst).size();
      long window = (long) timeoutMillis(timeoutSeconds);
      long startedAt = System.currentTimeMillis();
      Page opened = awaitNewTab(inst, before, window, null);
      Kv data = Kv.by("baseline", before).set("waitedMs", System.currentTimeMillis() - startedAt);
      if (opened == null) {
        RespBodyVo failure = RespBodyVo.fail("[" + ActionError.POPUP_NOT_OPENED + "] wait_for_new_tab 失败：" + window + " 毫秒内没有新页签");
        failure.setData(data.set("errorCode", ActionError.POPUP_NOT_OPENED).set("newTabOpened", false).set("tabCount", pagesOf(inst).size()));
        return failure;
      }
      describeNewTab(inst, opened, data);
      return RespBodyVo.ok(data);
    });
  }

  public RespBodyVo inputTextByIndex(Long browserId, int index, String value) {
    return inputTextByIndex(browserId, index, value, null);
  }

  /**
   * 按索引填文本
   *
   * @param mode {@code auto}(默认:能看见就用真实输入,看不见退回 JS 设值)/{@code native}/{@code type}/{@code js}
   */
  public RespBodyVo inputTextByIndex(Long browserId, int index, String value, String mode) {
    return withInstance(browserId, "没有找到对应的浏览器实例：" + browserId, inst -> {
      Locator locator = resolveIndex(inst, index, INPUT_SELECTOR);
      if (locator == null) {
        return RespBodyVo.fail("input_text 索引越界: " + index + indexHint(inst));
      }
      ActionOutcome outcome = new ActionOutcome();
      try {
        fillWithMode(locator, value, mode, outcome);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure("input_text", e));
      }
      return inputResult(outcome);
    });
  }

  public RespBodyVo uploadFile(Long browserId, int index, String path) {
    return uploadFile(browserId, index, null, path, null);
  }

  /**
   * 把服务端本地文件交给页面的 {@code input[type=file]}
   *
   * <p>
   * 三件事比原来好用了:
   * <ul>
   * <li><b>可以用选择器</b>:{@code display:none} 的 file input 根本进不了快照(没有索引),而
   * {@code setInputFiles} 本来就不要求元素可见——传 {@code selector} 就能直接传文件,不必先
   * 用 execute_js 把元素显示出来再重新取快照;</li>
   * <li><b>相对路径按服务端 upload 目录解析</b>:客户端先把文件 POST 到 {@code /playwright/upload},再把回执里的
   * {@code relativePath} 原样回填到这里即可(客户端-服务器模式下两边不是同一台机器);</li>
   * <li><b>文件不存在时说清怎么办</b>,而不是抛一句 Playwright 的英文错误。</li>
   * </ul>
   */
  public RespBodyVo uploadFile(Long browserId, Integer index, String selector, String path, Integer timeoutMs) {
    return uploadFile(browserId, index, selector, path, timeoutMs, null);
  }

  /**
   * 同上,额外支持 {@code frame}(file input 在跨域 iframe 里时用)
   */
  public RespBodyVo uploadFile(Long browserId, Integer index, String selector, String path, Integer timeoutMs,
      String frame) {
    return uploadFile(browserId, index, selector, path, timeoutMs, frame, null);
  }

  /**
   * 同上,额外支持 {@code nth}(选择器命中多个 file input 时显式指定用第几个)
   *
   * <p>
   * <b>为什么 upload_file 尤其需要它</b>:真实站点上的 file input 几乎都是隐藏的,而且常常**同时存在
   * 好几份**。实测 X 的投稿页上 {@code input[data-testid='fileInput']} 匹配到 2 个(发推弹窗里一个、
   * 后面内联编辑器里一个),两个都是 0×0 —— 动作类命令那套「优先挑可见的」在这里完全无从判断,
   * 只能按文档顺序取第一个。这次恰好蒙对了;顺序反过来就会把文件静默塞进另一个编辑器。
   * 所以这里除了收 {@code nth},回执还会**报出 {@code matched} 与 {@code chosenIndex}**,
   * 让调用方至少能发现「这里存在歧义」。
   *
   * @param nth 选择器命中多个时的序号(0 基);不传按文档顺序取第一个
   */
  public RespBodyVo uploadFile(Long browserId, Integer index, String selector, String path, Integer timeoutMs,
      String frame, Integer nth) {
    return withInstance(browserId, "没有找到对应的浏览器实例：" + browserId, inst -> {
      if ((selector == null || selector.isBlank()) && index == null) {
        return RespBodyVo.fail("upload_file 需要 index 或 selector 之一");
      }
      Path file = UploadStore.resolve(path);
      if (file == null) {
        return RespBodyVo.fail("upload_file 路径非法：" + path);
      }
      if (!Files.isRegularFile(file)) {
        return RespBodyVo.fail("upload_file 找不到文件：" + file
            + "（path 必须是**服务端**能打开的路径；客户端-服务器模式下请先把文件 POST 到 /playwright/upload，"
            + "再把回执里的 path 或 relativePath 传进来）");
      }
      // 大小在这条 path 分支上原来根本不查:50MB 以上的文件会被直接交给 setInputFiles,然后死在
      // Playwright 里,回一句英文的 "Cannot transfer files larger than 50Mb to a browser not
      // co-located with the server" —— 既不是我们的 errorCode,也不说该怎么办。
      // 这里只取值;真正的分流放到下面(要先知道目标元素才能决定走不走 CDP)。
      long fileSize = UploadStore.sizeOf(file);
      Locator locator;
      String target;
      Frame probeFrame;
      Kv pick = new Kv();
      if (selector != null && !selector.isBlank()) {
        // 权威的监听器探测(CDP)必须知道元素在哪个 frame 里:不传 frame 参数就是主 frame
        Frame root;
        try {
          root = frame == null || frame.isBlank() ? inst.page.mainFrame() : frameOf(inst, frame);
        } catch (IllegalArgumentException e) {
          return RespBodyVo.fail("upload_file 失败：" + e.getMessage());
        }
        probeFrame = root;
        target = "selector=" + selector + frameSuffix(frame);
        // 先数一次:命中 0 个时当场失败,不要等满可操作性超时再报一句「超时」——
        // 那会让调用方以为「元素在、只是不可点」,方向全错(与动作类命令的 ELEMENT_NOT_FOUND 同一条理由)
        int matched = root.locator(selector).count();
        if (matched == 0) {
          return RespBodyVo.fail(locateFailure("upload_file", target, new PlaywrightException(
              ActionError.ELEMENT_NOT_FOUND + " upload_file 的选择器 " + target + " 在页面里匹配到 0 个元素")));
        }
        if (nth != null && (nth < 0 || nth >= matched)) {
          return RespBodyVo.fail("upload_file 的 nth 越界：" + nth + "，该选择器共匹配 " + matched
              + " 个元素（nth 从 0 开始，可用 get_element_count 复核数量）");
        }
        boolean explicitNth = nth != null;
        int chosenIndex = explicitNth ? nth : 0;
        locator = explicitNth ? root.locator(selector).nth(nth) : root.locator(selector).first();
        pick.set("matched", matched);
        if (matched > 1 || explicitNth) {
          pick.set("chosenIndex", chosenIndex);
        }
        if (explicitNth) {
          pick.set("explicitNth", true).set("selectorNote",
              "按调用方指定的 nth=" + chosenIndex + " 定位（该选择器共匹配 " + matched + " 个元素）；显式指定时不做可见性挑选");
        } else if (matched > 1) {
          pick.set("visibleMatched", visibleMatches(root, selector, matched)).set("selectorNote",
              "选择器匹配到 " + matched + " 个元素,这次用的是第 " + chosenIndex
                  + " 个（file input 基本都是隐藏的,这里按**文档顺序**取第一个,不做可见性挑选）;"
                  + "要精确指定就传 nth,或把选择器写得更具体");
        }
      } else {
        locator = locatorOf(inst, index);
        target = "index=" + index;
        if (locator == null) {
          return RespBodyVo.fail("upload_file 索引越界: " + index + indexHint(inst));
        }
        probeFrame = frameForIndex(inst, inst.domState, index);
        if (probeFrame == null) {
          probeFrame = inst.page.mainFrame();
        }
      }
      Kv before = stateProbe(inst, probeFrame);
      if (fileSize > UploadStore.ENGINE_MAX_BYTES) {
        // 超过引擎上限:改走 CDP 的 DOM.setFileInputFiles,把**本地路径**直接交给浏览器
        // (浏览器就在本机,不需要 Playwright 那次「传输」)。
        //
        // 只在超限时才走这条路 —— 能正常传的文件仍然走 Playwright 原路,行为一字不变。
        if (selector == null || selector.isBlank()) {
          return RespBodyVo.fail(uploadTooLargeMessage(fileSize)
              + "另外:这条 CDP 兜底需要 CSS 选择器定位元素,而这次是用 index 定位的,走不了兜底 —— "
              + "请改用 selector 重新调用。");
        }
        RespBodyVo cdpFailure = uploadFileOverCdp(inst, frame, selector, file);
        if (cdpFailure != null) {
          return cdpFailure;
        }
      } else {
        try {
          locator.setInputFiles(file, new Locator.SetInputFilesOptions().setTimeout(actionTimeoutMs(timeoutMs)));
        } catch (PlaywrightException e) {
          return RespBodyVo.fail(locateFailure("upload_file", target, e));
        }
      }
      Kv data = Kv.by("filename", file.getFileName().toString()).set("path", file.toString())
          .set("size", UploadStore.sizeOf(file)).set("target", target).set("mode", "native");
      data.set(pick);
      // setInputFiles 的语义只是「把文件放进 input」,页面有没有消费完全是另一回事 —— 所以必须回读。
      // 顺序上**先取回执、再回读 input**:观察窗口(最多 500ms)正好给框架把文件收走的时间,
      // 回读看到的就是「被消费之后」的状态;而且回执里的 changed 本身就是回读结论要用的证据。
      Kv report = receipt(before, inst, probeFrame);
      data.set("changed", report.get("changed")).set("changeStatus", report.get("changeStatus"))
          .set("observationWindowMs", report.get("observationWindowMs"));
      appendUploadReadback(locator, probeFrame, elementResolveScript(inst, index, selector, nth), data,
          Boolean.TRUE.equals(report.getBoolean("changed")));
      if ("noListener".equals(data.getStr("consumed")) && Boolean.FALSE.equals(report.getBoolean("changed"))) {
        data.set("effective", false);
      }
      return RespBodyVo.ok(data);
    });
  }

  /**
   * 选择器命中的前 {@link #VISIBLE_SCAN_LIMIT} 个里,有几个是可见的
   *
   * <p>只在「命中多个」时才调用(upload_file 回执用):file input 基本都是隐藏的,报一个
   * {@code visibleMatched} 是为了让调用方看出「这个选择器是不是还捎带匹配到了别的可见元素」。
   * 数不出来就少报一个 —— 这只是附加信息,不该让一条上传命令失败。
   */
  private static int visibleMatches(Frame root, String selector, int matched) {
    int scanned = Math.min(matched, VISIBLE_SCAN_LIMIT);
    int visible = 0;
    for (int i = 0; i < scanned; i++) {
      try {
        if (root.locator(selector).nth(i).isVisible()) {
          visible++;
        }
      } catch (PlaywrightException ignored) {
        // 见上:附加信息,读不到就算了
      }
    }
    return visible;
  }

  /**
   * 给 CDP 用的「解析这个元素」表达式
   *
   * <p>优先用调用方给的 CSS 选择器;按索引定位时用快照里的 xpath。两条都拿不到就返回 null,
   * 这时只走启发式探测(结论会如实标成「未知」,而不是「没有」)。
   *
   * <p>带 {@code nth} 时要按序号取,不能用 {@code document.querySelector} —— 命中多个 file input 时
   * 它永远只认第一个,回读就会去问另一个元素,结论跟着错。
   */
  private static String elementResolveScript(BrowserInstance inst, Integer index, String selector) {
    return elementResolveScript(inst, index, selector, null);
  }

  private static String elementResolveScript(BrowserInstance inst, Integer index, String selector, Integer nth) {
    if (selector != null && !selector.isBlank()) {
      String all = "document.querySelectorAll(" + JSON.toJSONString(selector) + ")";
      return nth == null ? all + "[0]" : all + "[" + nth + "]";
    }
    if (index == null || inst.domState == null) {
      return null;
    }
    DOMElementNode node = inst.domState.getSelectorMap().get(index);
    if (node == null) {
      return null;
    }
    return "document.evaluate(" + JSON.toJSONString("/" + node.getXpath())
        + ", document, null, XPathResult.FIRST_ORDERED_NODE_TYPE, null).singleNodeValue";
  }

  /**
   * 现场重新解析 input 并读它的状态
   *
   * <p>
   * 用 {@code frame.evaluate} 而不是 {@code Locator.evaluate}:前者每次都重新查询 DOM(元素被框架
   * 替换过也能读到新的那个),而且**不会等**;后者会在节点脱离文档后一直等到默认 30 秒超时。
   *
   * @return 状态 Map;拿不到解析脚本时返回 null(交给调用方退回 Locator);脚本报错时返回带
   *         {@code readbackError} 的 Kv
   */
  private static Object readInputState(Frame frame, String elementScript) {
    if (frame == null || elementScript == null || elementScript.isBlank()) {
      return null;
    }
    try {
      return frame.evaluate("(() => { const el = (" + elementScript + ");"
          + " if (!el) return { elementGone: true };"
          + " return { filesLength: el.files ? el.files.length : null,"
          + " value: el.value ? String(el.value).slice(0, 200) : '',"
          + " disabled: !!el.disabled,"
          + " accept: el.getAttribute ? el.getAttribute('accept') : null }; })()");
    } catch (PlaywrightException e) {
      return Kv.by("readbackError", briefMessage(e.getMessage()));
    }
  }

  /** Read the current match without waiting for a consumed file input to reappear. */
  private static Object readInputStateViaLocator(Locator locator) {
    if (locator == null) {
      return null;
    }
    try {
      return locator.first().evaluateAll("([el]) => !el ? { elementGone: true } : ({"
          + " filesLength: el.files ? el.files.length : null,"
          + " value: el.value ? String(el.value).slice(0, 200) : '',"
          + " disabled: !!el.disabled,"
          + " accept: el.getAttribute('accept') })");
    } catch (PlaywrightException e) {
      return Kv.by("readbackError", briefMessage(e.getMessage()));
    }
  }

  /**
   * 上传之后回读 input 的真实状态
   *
   * <p>
   * <b>为什么必须回读</b>:实测企业微信后台的营业执照上传,{@code upload_file} 回了 {@code ok:true},页面却
   * 一直停在「请上传工商营业执照」。根因是那个 {@code <input class="uploadInput">} **没有挂任何事件监听器**
   * (Vue 2 的 {@code el._vei} 为空):{@code setInputFiles} 把 {@code input.files} 设好了,但派发的
   * {@code change} 到不了框架的 handler,组件的 {@code upload()} 从来没被调用。
   *
   * <p>
   * 「报成功但没生效」比报错危险得多 —— 它会把排查引到选择器、文件、接口上去。所以这里把三件事一起回读:
   * <ul>
   * <li>{@code filesLength}:input 里现在到底有几个文件(正常应当是 1);</li>
   * <li>{@code listeners}/{@code hasListeners}:这个 input 挂了哪些事件(见 {@link ListenerProbe#probe});</li>
   * <li>{@code consumed}:启发式结论 {@code listened} / {@code noListener} / {@code unknown}。</li>
   * </ul>
   *
   * @param frame        {@code locator} 所在的 frame;null 表示主 frame(权威探测要拿它开 CDP 会话)
   * @param elementScript 解析该元素的 JS 表达式,给 CDP 用;为 null 时只走启发式
   */
  private static void appendUploadReadback(Locator locator, Frame frame, String elementScript, Kv data,
      boolean pageChanged) {
    // 1) 读 input 自身状态。**优先现场重新解析 DOM,不要走 Locator**:实测 setInputFiles 之后框架会
    //    把原来的 input 换掉(企业微信的上传组件就是这样),此时 Locator 已指向脱离文档的节点,
    //    Locator.evaluate 会一直等到 30 秒超时才抛,把一次成功的上传写成
    //    readbackError: "Timeout 30000ms exceeded."。frame.evaluate 现场查询既读得到新节点、也不会等。
    Object raw = readInputState(frame, elementScript);
    if (raw == null) {
      raw = readInputStateViaLocator(locator);
    }
    if (raw instanceof Map) {
      Map<?, ?> state = (Map<?, ?>) raw;
      data.putAll(state);
      if (Boolean.TRUE.equals(state.get("elementGone"))) {
        data.set("readbackNote", "回读时这个 input 已经不在页面上了：SPA 的上传组件常在收下文件后把原节点"
            + "换掉（这正是老版本回读会等满 30 秒超时的原因）。**这不代表上传失败**，请以页面为准。");
      } else if (state.get("filesLength") instanceof Number
          && ((Number) state.get("filesLength")).intValue() == 0) {
        data.set("readbackNote", "input 里现在是 0 个文件：框架已经把文件收走并重置了它，"
            + "这通常是**上传成功**的信号，请以页面上的文件名 / 回执里的 changed 为准。");
      }
    }
    Kv probe = ListenerProbe.probe(locator, frame, elementScript);
    if (!Boolean.TRUE.equals(probe.getBoolean("found"))) {
      data.set("consumed", "unknown");
      data.set("readbackHint", "没能读到这个 input 的监听器信息（元素可能已在框架重渲染后被替换）。"
          + (pageChanged
              ? "**页面已经发生变化，动作很可能已生效**，请以页面上的文件名或 data.changed 为准，"
                  + "不要盲目重传——重传可能产生两份。"
              : "**这不代表上传失败**，请以页面上的文件名或 data.changed 为准。"));
      return;
    }
    data.set("listeners", Kv.by("vue2", probe.get("vue2")).set("vue3", probe.get("vue3"))
        .set("react", probe.get("react")).set("inline", probe.get("inline"))
        .set("jquery", probe.get("jquery")).set("events", probe.get("listeners")))
        .set("listenerDetection", probe.get("detection"));
    Object has = probe.get("hasListeners");
    if (Boolean.TRUE.equals(has)) {
      data.set("hasListeners", true).set("consumed", "listened");
    } else if (Boolean.FALSE.equals(has)) {
      // 浏览器自己报的监听器清单是空的 —— 这就是「报成功但没生效」的根因,必须明说
      data.set("hasListeners", false).set("consumed", "noListener");
      String note = ListenerProbe.note(probe);
      if (note != null) {
        data.set("hint", note);
      }
    } else {
      // 没探到不等于没有:原生 addEventListener 在元素上不留痕迹,只能报「未知」
      data.set("hasListeners", null).set("consumed", "unknown");
      String note = ListenerProbe.note(probe);
      if (note != null) {
        data.set("hint", note);
      }
    }
  }

  /** Capture chooser events, including detached inputs created by framework dialogs. */
  public RespBodyVo uploadFileChooser(Long browserId, String trigger, String path, Integer timeoutMs,
      String frame, String responseUrl) {
    Path file = UploadStore.resolve(path);
    if (!Files.isRegularFile(file)) { return RespBodyVo.fail(400, "Upload file does not exist"); }
    return withInstance(browserId, inst -> {
      Locator button = frameOf(inst, frame).locator(trigger);
      if (button.count() != 1) { return RespBodyVo.fail(400, "File chooser trigger must match exactly one element"); }
      CommandControl.checkpoint("file-chooser");
      FileChooser chooser = inst.page.waitForFileChooser(
          new Page.WaitForFileChooserOptions().setTimeout(actionTimeoutMs(timeoutMs)),
          () -> button.click(clickOptions(timeoutMs)));
      Kv data = Kv.by("filename", file.getFileName().toString()).set("mode", "file-chooser")
          .set("frameworkAccepted", "unknown").set("uploadCompleted", "unknown");
      Runnable select = () -> {
        CommandControl.checkpoint("file-selection");
        chooser.setFiles(file, new FileChooser.SetFilesOptions().setTimeout(actionTimeoutMs(timeoutMs)));
        data.set("fileSelected", true);
      };
      if (responseUrl != null && !responseUrl.isBlank()) {
        try {
          Response response = inst.page.waitForResponse(r -> r.url().contains(responseUrl),
              new Page.WaitForResponseOptions().setTimeout(actionTimeoutMs(timeoutMs)), select);
          data.set("response", Kv.by("url", response.url()).set("status", response.status()).set("ok", response.ok()))
              .set("responseObserved", true);
          String transferError = response.finished();
          data.set("uploadCompleted", transferError == null && response.ok());
          if (transferError != null) { data.set("observationError", transferError); }
        } catch (PlaywrightException timeout) {
          data.set("responseObserved", false).set("observationError", briefMessage(timeout.getMessage()));
          if (!Boolean.TRUE.equals(data.getBoolean("fileSelected"))) { throw timeout; }
        }
      } else {
        select.run();
      }
      try {
        data.set("inputReadback", chooser.element().evaluate("e => ({connected:e.isConnected,count:e.files ? e.files.length : 0,names:Array.from(e.files || [],f=>f.name)})"));
      } catch (PlaywrightException unavailable) {
        data.set("inputReadbackError", briefMessage(unavailable.getMessage()));
      }
      return RespBodyVo.ok(data);
    });
  }

  /**
   * 一步到位上传:直接把文件内容(base64 或 URL)交给页面,不必先 POST 到 {@code /playwright/upload}
   *
   * <p>
   * <b>为什么加它</b>:客户端-服务器模式下,原本要「先 POST /playwright/upload 拿服务端路径,再调
   * {@code upload_file}」两次往返;文件小(图样、证件照几十 KB)的时候,直接内联传更省事。
   *
   * <p>
   * 两种来源二选一:
   * <ul>
   * <li>{@code contentBase64}:内容直接内联(base64 文本,允许带 {@code data:image/jpeg;base64,} 前缀);</li>
   * <li>{@code url}:由**服务端**去下载(适合文件已经在某个可访问的地址上,不必先下载到客户端)。</li>
   * </ul>
   *
   * <p>
   * 内容会先按 {@code filename} 落进服务端暂存目录(与 {@code /playwright/upload} 同一个目录、同一套
   * 文件名清洗与大小上限),所以回执里同样有 {@code path}/{@code relativePath},后续还能用
   * {@code upload_file} 复用这份文件。
   *
   * @param filename      文件名(会被清洗);只给 contentType 时会自动补扩展名
   * @param contentType   内容类型,可选(用于补扩展名与回执)
   * @param contentBase64 base64 内容,与 url 二选一
   * @param url           服务端下载地址,与 contentBase64 二选一
   */
  public RespBodyVo uploadFileInline(Long browserId, Integer index, String selector, String filename,
      String contentType, String contentBase64, String url, Integer timeoutMs) {
    return uploadFileInline(browserId, index, selector, filename, contentType, contentBase64, url, timeoutMs, null);
  }

  /** 同上,额外支持 {@code frame} */
  public RespBodyVo uploadFileInline(Long browserId, Integer index, String selector, String filename,
      String contentType, String contentBase64, String url, Integer timeoutMs, String frame) {
    return uploadFileInline(browserId, index, selector, filename, contentType, contentBase64, url, timeoutMs, frame,
        null);
  }

  /** 同上,额外支持 {@code nth}(选择器命中多个 file input 时显式指定用第几个,见 {@link #uploadFile}) */
  public RespBodyVo uploadFileInline(Long browserId, Integer index, String selector, String filename,
      String contentType, String contentBase64, String url, Integer timeoutMs, String frame, Integer nth) {
    return withInstance(browserId, "没有找到对应的浏览器实例：" + browserId, inst -> {
      if ((contentBase64 == null || contentBase64.isBlank()) && (url == null || url.isBlank())) {
        return RespBodyVo.fail("upload_file 需要 path,或 contentBase64 / url 之一");
      }
      byte[] data;
      String resolvedContentType = contentType;
      try {
        if (contentBase64 != null && !contentBase64.isBlank()) {
          String payload = contentBase64.trim();
          // 允许直接贴 data URI
          int comma = payload.indexOf(',');
          if (payload.startsWith("data:") && comma > 0) {
            String header = payload.substring(5, comma);
            int semicolon = header.indexOf(';');
            if (resolvedContentType == null) {
              resolvedContentType = semicolon > 0 ? header.substring(0, semicolon) : header;
            }
            payload = payload.substring(comma + 1);
          }
          data = Base64.getDecoder().decode(payload.replaceAll("\\s+", ""));
        } else {
          data = download(url, resolvedContentType);
          if (resolvedContentType == null) {
            resolvedContentType = contentTypeOf(url);
          }
        }
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("upload_file 失败：contentBase64 不是合法的 base64（" + e.getMessage() + "）");
      } catch (IOException e) {
        return RespBodyVo.fail("upload_file 失败：下载 " + url + " 出错（" + briefMessage(e.getMessage()) + "）");
      }
      Kv saved;
      try {
        saved = UploadStore.save(filename, resolvedContentType, data);
      } catch (IOException e) {
        return RespBodyVo.fail("upload_file 失败：写入服务端暂存目录出错（" + briefMessage(e.getMessage()) + "）");
      }
      RespBodyVo uploaded = uploadFile(browserId, index, selector, saved.getStr("path"), timeoutMs, frame, nth);
      if (!uploaded.isOk()) {
        return uploaded;
      }
      Kv data2 = uploaded.getData() instanceof Kv ? (Kv) uploaded.getData() : new Kv();
      data2.set(saved);
      data2.set("source", contentBase64 != null && !contentBase64.isBlank() ? "contentBase64" : "url");
      uploaded.setData(data2);
      return uploaded;
    });
  }

  /** 服务端下载一个 URL 的内容(有大小上限与超时,避免把内存或磁盘撑爆) */
  private static byte[] download(String url, String contentType) throws IOException {
    long limit = UploadStore.maxBytes();
    java.net.URI uri;
    try {
      uri = java.net.URI.create(url.trim());
    } catch (IllegalArgumentException e) {
      throw new IOException("URL 不合法");
    }
    java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofSeconds(15)).followRedirects(
            java.net.http.HttpClient.Redirect.NORMAL)
        .build();
    java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(uri)
        .timeout(java.time.Duration.ofSeconds(60)).GET().build();
    try {
      java.net.http.HttpResponse<byte[]> response = client.send(request,
          java.net.http.HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() / 100 != 2) {
        throw new IOException("HTTP " + response.statusCode());
      }
      byte[] body = response.body();
      if (limit > 0 && body.length > limit) {
        throw new IOException("下载内容超过上限:" + body.length + " 字节 > " + limit + " 字节");
      }
      return body;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("下载被中断");
    }
  }

  /** 从 URL 猜内容类型(猜不到返回 null,交给 UploadStore 处理) */
  private static String contentTypeOf(String url) {
    String lower = url == null ? "" : url.toLowerCase(java.util.Locale.ROOT);
    if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
      return "image/jpeg";
    }
    if (lower.endsWith(".png")) {
      return "image/png";
    }
    if (lower.endsWith(".webp")) {
      return "image/webp";
    }
    if (lower.endsWith(".pdf")) {
      return "application/pdf";
    }
    return null;
  }

  public RespBodyVo switchTab(Long browserId, int pageIndex) {
    return withInstance(browserId, inst -> {
      List<Page> pages = pagesOf(inst);
      if (pageIndex < 0 || pageIndex >= pages.size()) {
        return RespBodyVo.fail("switch_tab 页签索引越界: " + pageIndex);
      }
      inst.page = pages.get(pageIndex);
      // 快照是按页签拍的:切页签后不失效,interactiveElements/get_browser_state 还会拿旧页签的
      // 索引与坐标回答新页签(实测踩过:切到弹出的通话页签后元素 rect/className 全是 None)。
      // 与快照失败时的处理一致,留给下一次快照命令按新页签重建。
      inst.domState = null;
      inst.snapshotInvalidated = true;
      // 有头模式下把页签带到最前,否则人工看到的还是原来那个页签
      activate(inst.page);
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo closeTab(Long browserId, int pageIndex) {
    return withInstance(browserId, inst -> {
      List<Page> pages = pagesOf(inst);
      if (pageIndex < 0 || pageIndex >= pages.size()) {
        return RespBodyVo.fail("close_tab 页签索引越界: " + pageIndex);
      }
      Page toClose = pages.get(pageIndex);
      boolean wasCurrent = inst.page == toClose;
      toClose.close();
      inst.pages.remove(toClose);
      if (wasCurrent) {
        // 关掉的是当前页:换一个还活着的页签,人工看到的窗口也跟着切
        recoverCurrentPage(inst);
      }
      return RespBodyVo.ok();
    });
  }

  /**
   * 把页面带到最前(激活页签)。
   *
   * <p>
   * Playwright 的 switch_tab / new_tab 只改服务端记录的当前页,有头模式下浏览器窗口里
   * 显示的仍是原来那个页签,人工看不到智能体正在操作哪一页。这里统一调用 bringToFront
   * 让窗口跟着切换;无头模式调用无副作用,页面已关闭时忽略异常。
   */
  private void activate(Page page) {
    try {
      page.bringToFront();
    } catch (PlaywrightException e) {
      // 页面已关闭或上下文已销毁,不影响后续动作
    }
  }

  /**
   * 把指定页签(默认当前页签)带到窗口最前,返回 data.pageIndex
   *
   * <p>
   * switch_tab / new_tab 已经会自动带前,这个接口是给"我只是想让人看一眼这一页"用的:
   * 不改当前操作页,只切窗口。有头模式下人工能立刻看到。
   */
  public RespBodyVo bringToFront(Long browserId, Integer pageIndex) {
    return withInstance(browserId, inst -> {
      List<Page> pages = pagesOf(inst);
      if (pageIndex == null) {
        activate(inst.page);
        return RespBodyVo.ok(Kv.by("pageIndex", pages.indexOf(inst.page)).set("url", inst.page.url()));
      }
      if (pageIndex < 0 || pageIndex >= pages.size()) {
        return RespBodyVo.fail("bring_to_front 页签索引越界: " + pageIndex);
      }
      activate(pages.get(pageIndex));
      return RespBodyVo.ok(Kv.by("pageIndex", pageIndex).set("url", pages.get(pageIndex).url()));
    });
  }

  /**
   * 按 URL 匹配切换当前页签,返回 data.pageIndex
   *
   * <p>
   * 页签多了以后 index 不稳定(实测点一次菜单会弹出两个同 URL 的重复页签),按 URL 找更可靠。 url 支持 Playwright
   * 通配写法(`**` 匹配任意字符),也支持子串;匹配到多个时取第一个。
   */
  public RespBodyVo switchTabByUrl(Long browserId, String url) {
    return withInstance(browserId, inst -> {
      List<Page> pages = pagesOf(inst);
      for (int i = 0; i < pages.size(); i++) {
        String current = pages.get(i).url();
        if (urlMatches(current, url)) {
          inst.page = pages.get(i);
          activate(inst.page);
          return RespBodyVo.ok(Kv.by("pageIndex", i).set("url", current).set("title", safeTitle(pages.get(i))));
        }
      }
      return RespBodyVo.fail("switch_tab_by_url 没匹配到页签: " + url + ",当前页签:" + tabs(inst));
    });
  }

  /**
   * 关掉除指定页签之外的全部页签,返回 data.closed 与 data.remaining
   *
   * <p>
   * pageIndex 不传时保留当前页签。关重复页签用这个最省事:一个个 close_tab 会因为 索引整体前移而关错。
   */
  public RespBodyVo closeOtherTabs(Long browserId, Integer pageIndex) {
    return withInstance(browserId, inst -> {
      List<Page> pages = pagesOf(inst);
      Page keep;
      if (pageIndex == null) {
        keep = inst.page;
      } else {
        if (pageIndex < 0 || pageIndex >= pages.size()) {
          return RespBodyVo.fail("close_other_tabs 页签索引越界: " + pageIndex);
        }
        keep = pages.get(pageIndex);
      }
      int closed = 0;
      for (Page page : pages) {
        if (page == keep) {
          continue;
        }
        try {
          page.close();
          closed++;
        } catch (PlaywrightException e) {
          log.debug("关闭页签失败:{}", briefMessage(e.getMessage()));
        }
      }
      inst.page = keep;
      activate(keep);
      List<Page> remaining = pagesOf(inst);
      return RespBodyVo.ok(Kv.by("closed", closed).set("remaining", remaining.size())
          .set("pageIndex", remaining.indexOf(keep)).set("url", keep.url()));
    });
  }

  /**
   * 提取页面可见文本,extractLinks 为 true 时同时返回页面链接
   *
   * <p>
   * 文本取 document.body.innerText,读取前会临时隐藏 get_browser_state 画的高亮层,避免高亮序号混进正文。
   *
   * <p>
   * 上限默认 20000 字符(见 {@link #defaultExtractMaxChars()},可用 {@code browser.extract.maxChars} 改),
   * 并**如实回报有没有被截断** —— 以前只在 JS 里悄悄 {@code slice} 一刀,回执里既没有全长也没有
   * {@code truncated},调用方只能靠"看着像到头了"判断,于是把半篇文章当成全文交给模型。
   */
  public RespBodyVo extractStructuredData(Long browserId, String query, boolean extractLinks) {
    return withInstance(browserId, inst -> {
      int limit = defaultExtractMaxChars();
      try {
        Object out = inst.page.evaluate("() => {"
            + " const c = document.getElementById('playwright-highlight-container');"
            + " const prev = c ? c.style.display : null;" + " if (c) c.style.display = 'none';"
            + " const raw = document.body ? document.body.innerText : '';"
            + " const t = raw.slice(0, " + limit + ");"
            + " if (c) c.style.display = prev || '';" + " return {text: t, total: raw.length}; }");
        String text = null;
        int total = 0;
        if (out instanceof java.util.Map) {
          java.util.Map<?, ?> map = (java.util.Map<?, ?>) out;
          text = map.get("text") == null ? "" : String.valueOf(map.get("text"));
          Object rawTotal = map.get("total");
          total = rawTotal instanceof Number ? ((Number) rawTotal).intValue() : text.length();
        } else {
          text = out == null ? "" : String.valueOf(out);
          total = text.length();
        }
        Kv kv = Kv.by("query", query).set("text", text).set("length", total)
            .set("truncated", total > limit).set("limit", limit);
        if (total > limit) {
          kv.set("truncatedHint", "正文共 " + total + " 字符,这里只回了前 " + limit
              + " 字符。要用全文请调大 " + MAX_CHARS_KEY + ",或改用 find_text 只取关心的片段");
        }
        if (extractLinks) {
          kv.set("links", linksIn(inst.page.mainFrame()));
        }
        return RespBodyVo.ok(kv);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("extract_structured_data 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  /** 正文 / Markdown 提取的默认字符上限的配置键 */
  public static final String MAX_CHARS_KEY = "browser.extract.maxChars";

  /** 兜底上限:配置没给或给得不合法时用它(与历史行为一致) */
  private static final int FALLBACK_EXTRACT_MAX_CHARS = 20000;

  /**
   * 正文 / Markdown 提取的默认上限
   *
   * <p>
   * 抽成配置是因为 20000 这个数对**两种极端**都不合适:公告类页面整页动辄三四万字符(默认值一到就截断,
   * 实测为了拿全一张表反而要多取一次),而只想要一小段时又太大。{@code extract_structured_data} 与
   * {@code extract_markdown} 共用这一个键,免得两条命令各有一套默认值。
   */
  static int defaultExtractMaxChars() {
    String configured = ChromeBrowser.config(MAX_CHARS_KEY);
    if (configured != null) {
      try {
        int parsed = Integer.parseInt(configured.trim());
        if (parsed > 0) {
          return parsed;
        }
      } catch (NumberFormatException ignored) {
        // 配错了就退回默认值:这里不该因为一个配置项把命令打死
      }
    }
    return FALLBACK_EXTRACT_MAX_CHARS;
  }

  /**
   * 把页面(或页面上的某个元素)转成 Markdown
   *
   * <p>
   * <b>它和 {@code extract_structured_data} 的分工</b>:那条返回 {@code innerText} 正文,表格会被
   * **按单元格逐行摊平** —— 表头与数据格交替出现,列对应关系只能靠位置猜,合并单元格直接丢失。
   * 这条返回真正的 Markdown,表格是 GFM 表格({@code | 表头 |} / {@code | --- |} / {@code | 数据 |}),
   * 行列关系是显式的。**只要页面上有表格、或者结构本身携带信息,就该用这条**;只想要一段纯文本时
   * {@code extract_structured_data} 更省。
   *
   * <p>
   * {@code selector} 为空时转整个 {@code <body>}(整页列表/公告正文的常见用法);给了选择器就只转命中的
   * **第一个**元素 —— 「只要那张表」时用它,能省掉整页噪声。一个选择器命中多个而你要的是后面那个,传
   * {@code nth}(0 基);先调 {@code list_tables} 拿到现成的选择器与序号更省事。
   * 选择器在跨域 iframe 里时传 {@code frame}(索引、序号或 URL/name 子串,与 {@code get_element_count} 同一套约定)。
   *
   * <p>
   * 返回 {@code markdown} 与它的 {@code length};超过上限时截断并把 {@code truncated} 置为 true
   * (默认值与 {@code extract_structured_data} 同源,见 {@code browser.extract.maxChars},可用
   * {@code maxChars} 按次覆盖)。{@code source} 说明这次转的是什么
   * ({@code body} 或你给的选择器),{@code url} / {@code title} 是当前页面的地址与标题 ——
   * 一次调用就能把「哪一页的什么内容」拼进上下文,不用再单独调 {@code get_url} / {@code get_title}。
   * {@code includeLinks} 为 true 时另附页面链接清单(与 {@code extract_structured_data} 同格式)。
   */
  public RespBodyVo extractMarkdown(Long browserId, String selector, String frame, boolean includeLinks,
      Integer maxChars, Integer nth) {
    return withInstance(browserId, inst -> {
      int limit = maxChars == null || maxChars <= 0 ? defaultExtractMaxChars() : maxChars;
      try {
        Frame target = frameOf(inst, frame);
        String html;
        String source;
        if (selector == null || selector.trim().isEmpty()) {
          Object body = target.evaluate("() => document.body ? document.body.innerHTML : ''");
          html = body == null ? "" : String.valueOf(body);
          source = "body";
        } else {
          Locator locator = pickNth(target, selector, nth, "extract_markdown");
          Object outer = locator.evaluate("el => el.outerHTML");
          html = outer == null ? "" : String.valueOf(outer);
          source = nth == null ? selector : selector + " >> nth=" + nth;
        }

        String markdown = HtmlMarkdown.toMarkdown(html);
        int length = markdown.length();
        boolean truncated = length > limit;
        Kv kv = Kv.by("markdown", truncated ? markdown.substring(0, limit) : markdown).set("length", length)
            .set("truncated", truncated).set("source", source).set("url", inst.page.url())
            .set("title", inst.page.title());
        if (includeLinks) {
          kv.set("links", linksIn(target));
        }
        return RespBodyVo.ok(kv);
      } catch (IllegalArgumentException e) {
        // frame 序号越界 / 匹配不到 frame / nth 越界:原因在消息里,原样带出
        return RespBodyVo.fail("extract_markdown 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("extract_markdown 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  public RespBodyVo extractMarkdown(Long browserId, String selector, String frame, boolean includeLinks,
      Integer maxChars) {
    return extractMarkdown(browserId, selector, frame, includeLinks, maxChars, null);
  }

  /**
   * 按选择器取元素,{@code nth} 为 null 时取第一个
   *
   * <p>
   * <b>为什么要显式支持 nth</b>:一个选择器命中多个是常态(页面上同名的表格、同款的按钮),而
   * 「取第一个」并不总是调用方要的那个。以前只能在"把选择器写得更具体"和"改用索引"之间绕,而
   * 索引要先生成快照 —— 为了点第 2 个分页按钮取一次快照实在不值。命中 0 个与 nth 越界都给出
   * 明确原因(而不是等到可操作性超时)。
   */
  static Locator pickNth(Frame root, String selector, Integer nth, String action) {
    Locator all = root.locator(selector);
    int matched = all.count();
    if (matched == 0) {
      throw new IllegalArgumentException(action + " 的选择器 " + selector + " 在页面里匹配到 0 个元素:"
          + "这不是超时也不是被遮挡 —— 先 get_element_count 复核数量,再检查选择器里的父子/兄弟关系"
          + similarElements(root, selector));
    }
    if (nth == null) {
      return all.first();
    }
    if (nth < 0 || nth >= matched) {
      throw new IllegalArgumentException("nth 越界：" + nth + "，该选择器共匹配 " + matched
          + " 个元素（nth 从 0 开始）；要精确定位请先用 list_tables 或 get_element_count 看清单");
    }
    return all.nth(nth);
  }

  /** 页面链接清单:文本截到 80 字符,`href` 用解析后的绝对地址 */
  private static Object linksIn(Frame frame) {
    return frame.evaluate("() => Array.from(document.querySelectorAll('a[href]'))"
        + ".map(a => ({text: (a.innerText || '').trim().slice(0, 80), href: a.href}))");
  }

  /** 单张图片的落盘上限:比上传上限更紧一些,页面上的图不该拖垮磁盘 */
  private static final long MAX_IMAGE_BYTES = 64L * 1024 * 1024;

  /**
   * 把页面上的图片**原始文件**取下来存到服务端
   *
   * <p>
   * <b>为什么截图不够用</b>:{@code get_element_screenshot} 截的是"这个元素在屏幕上长什么样",而很多
   * 场景要的是**原始文件本身** —— 政府公告里的「建设用地明细表」、票据、图章,原件是 1500px 的扫描图,
   * 截成屏幕尺寸再 OCR 会明显掉字;而 {@code ocr_image} 要的正是"服务端上的一个文件"。
   * 以前只能跳出工具、用 shell 去下载(还要自己补 Referer/UA),这条命令把这个缺口补上。
   *
   * <p>
   * 取值顺序:<b>先让浏览器自己带 cookie 去取</b>({@code page.context().request()},同源与需要登录的
   * 图都能拿到),失败再退回**页面内 fetch + base64**(对付只让页面自己取、或带防盗链的站点)。
   * 两条路都失败才如实报错,并把失败原因写进 {@code data.note},不让调用方去猜"为什么图是空的"。
   *
   * <p>
   * 落盘位置是 {@code data/<id>/}(与截图同一处),所以回执里的 {@code url} 可以直接 GET、贴给人看;
   * {@code path} 可以直接喂给 {@code ocr_image -p path=…}。文件名可传 {@code filename} 指定(会被清洗),
   * 不传就自动编号。
   */
  public RespBodyVo downloadImage(Long browserId, Integer index, String selector, String frame, String filename) {
    return withInstance(browserId, inst -> {
      try {
        Frame target = frameOf(inst, frame);
        Locator locator;
        if (index != null) {
          locator = locatorOf(inst, index);
          if (locator == null) {
            return RespBodyVo.fail("download_image 索引越界: " + index + indexHint(inst));
          }
        } else if (selector != null && !selector.trim().isEmpty()) {
          locator = pickNth(target, selector, null, "download_image");
        } else {
          return RespBodyVo.fail("download_image 需要 index 或 selector 之一");
        }

        String src = stringOf(locator.evaluate("el => el.currentSrc || el.src || ''"));
        if (src == null || src.isEmpty()) {
          return RespBodyVo.fail("download_image 失败：这个元素不是图片（没有 src/currentSrc）");
        }
        String alt = stringOf(locator.getAttribute("alt"));

        byte[] bytes = null;
        String contentType = null;
        String via = null;
        String apiNote = null;
        try {
          APIResponse response = inst.page.context().request().get(src);
          if (response.ok()) {
            bytes = response.body();
            contentType = response.headers().get("content-type");
            via = "browser-context";
          } else {
            apiNote = "带 cookie 直接取返回 HTTP " + response.status();
          }
        } catch (RuntimeException e) {
          apiNote = "带 cookie 直接取失败:" + briefMessage(e.getMessage());
        }
        if (bytes == null || bytes.length == 0) {
          // 退回页面内 fetch:跨域图片若站点没放行 CORS 也会失败,那时 apiNote 就是结论
          Object fetched = target.evaluate("async (url) => {"
              + " try { const r = await fetch(url, {credentials: 'include'});"
              + " if (!r.ok) return {error: 'fetch 返回 HTTP ' + r.status};"
              + " const buf = await r.arrayBuffer(); const u = new Uint8Array(buf); let s = '';"
              + " const CH = 0x8000;"
              + " for (let i = 0; i < u.length; i += CH) { s += String.fromCharCode.apply(null, u.subarray(i, i + CH)); }"
              + " return {b64: btoa(s), type: r.headers.get('content-type') || ''}; }"
              + " catch (e) { return {error: String(e && e.message || e)}; } }", src);
          if (fetched instanceof java.util.Map) {
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) fetched;
            Object b64 = map.get("b64");
            if (b64 != null) {
              bytes = Base64.getDecoder().decode(String.valueOf(b64));
              contentType = stringOf(map.get("type"));
              via = "in-page-fetch";
            } else {
              String reason = stringOf(map.get("error"));
              return RespBodyVo.fail("download_image 失败：取不到这张图（" + (apiNote == null ? "" : apiNote + "；")
                  + "页面内 fetch：" + reason + "）。防盗链或跨域限制时,可以改用 get_element_screenshot 截图后再 ocr_image");
            }
          }
        }
        if (bytes == null || bytes.length == 0) {
          return RespBodyVo.fail("download_image 失败：取到的内容是空的（" + apiNote + "）");
        }
        if (bytes.length > MAX_IMAGE_BYTES) {
          return RespBodyVo.fail("download_image 失败：图片 " + bytes.length + " 字节，超过上限 " + MAX_IMAGE_BYTES + " 字节");
        }

        // dataDir() 给的是相对启动目录的 data/<id>:这里要写文件、还要做前缀校验,
        // 先统一成绝对路径 —— 拿相对路径去和一个绝对前缀比 startsWith,永远为假(实测踩过)
        Path dir = dataDir(inst.id).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        String name = UploadStore.sanitize(filename);
        if (name == null) {
          name = "img-" + inst.shotSeq.incrementAndGet() + imageExtension(contentType, src);
        }
        Path file = dir.resolve(name).normalize();
        if (!file.startsWith(dir)) {
          return RespBodyVo.fail("download_image 失败：文件名非法：" + filename);
        }
        Files.write(file, bytes);

        Kv kv = Kv.by("filename", file.getFileName().toString()).set("path", file.toString())
            .set("size", bytes.length).set("sha256", UploadStore.sha256(bytes)).set("contentType", contentType)
            .set("srcUrl", src).set("via", via)
            .set("hint", "path 可直接交给 ocr_image（-p path=…）识别；url 可直接 GET、贴给人看");
        if (alt != null && !alt.isEmpty()) {
          kv.set("alt", alt);
        }
        Object natural = locator.evaluate("el => ({w: el.naturalWidth || 0, h: el.naturalHeight || 0})");
        if (natural instanceof java.util.Map) {
          java.util.Map<?, ?> map = (java.util.Map<?, ?>) natural;
          kv.set("naturalWidth", map.get("w")).set("naturalHeight", map.get("h"));
        }
        String url = shotUrl(inst, file.toString());
        if (url != null) {
          kv.set("url", url);
        }
        return RespBodyVo.ok(kv);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("download_image 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("download_image 失败：" + briefMessage(e.getMessage()));
      } catch (IOException e) {
        return RespBodyVo.fail("download_image 失败：写文件出错：" + e.getMessage());
      }
    });
  }

  /** 按 content-type 猜扩展名,猜不出就从 URL 路径取,再不行给 .bin */
  private static String imageExtension(String contentType, String src) {
    String fromType = UploadStore.extensionForContentType(contentType);
    if (fromType != null && !fromType.isEmpty()) {
      return fromType;
    }
    String path = src == null ? "" : src;
    int query = path.indexOf('?');
    if (query >= 0) {
      path = path.substring(0, query);
    }
    int slash = path.lastIndexOf('/');
    int dot = path.lastIndexOf('.');
    if (dot > slash && dot < path.length() - 1 && path.length() - dot <= 6) {
      return path.substring(dot).toLowerCase(java.util.Locale.ROOT);
    }
    return ".bin";
  }

  /**
   * 在页面文本里找东西,回命中位置与前后文
   *
   * <p>
   * <b>为什么要有它</b>:调用方想知道的常常只是整页里的**一行**(某个文号在不在、某个乡镇有哪几行),
   * 而把整页文本拉回上下文既慢又贵。这条命令把"找"留在服务端:给一个词或一条正则,拿回每处命中
   * 的前后 {@code contextChars} 个字符、所在行号与命中总数。
   *
   * <p>
   * 取文本的规则与 {@code extract_structured_data} 一致({@code innerText},读前隐藏高亮层),
   * 所以**图里的字它同样找不到** —— 那种情况先用 {@code download_image} + {@code ocr_image}。
   * {@code selector} 非空时只在该元素内找;跨域 iframe 要传 {@code frame}。
   */
  public RespBodyVo findText(Long browserId, String needle, Boolean regex, Integer contextChars,
      Integer maxMatches, String selector, String frame) {
    return withInstance(browserId, inst -> {
      try {
        Frame target = frameOf(inst, frame);
        String source;
        String text;
        if (selector == null || selector.trim().isEmpty()) {
          text = stringOf(target.evaluate("() => {"
              + " const c = document.getElementById('playwright-highlight-container');"
              + " const prev = c ? c.style.display : null; if (c) c.style.display = 'none';"
              + " const v = document.body ? document.body.innerText : '';"
              + " if (c) c.style.display = prev || ''; return v; }"));
          source = "body";
        } else {
          Locator locator = pickNth(target, selector, null, "find_text");
          text = stringOf(locator.evaluate("el => {"
              + " const c = el.ownerDocument.getElementById('playwright-highlight-container');"
              + " const prev = c ? c.style.display : null; if (c) c.style.display = 'none';"
              + " const v = el.innerText || '';"
              + " if (c) c.style.display = prev || ''; return v; }"));
          source = selector;
        }
        Kv result = TextSearch.find(text, needle, Boolean.TRUE.equals(regex),
            contextChars == null ? 0 : contextChars, maxMatches == null ? 0 : maxMatches);
        result.set("source", source).set("textLength", text == null ? 0 : text.length());
        return RespBodyVo.ok(result);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("find_text 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("find_text 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  /**
   * 列出页面上的表格,并给出可直接用的选择器
   *
   * <p>
   * 以前找一张表要走三步:{@code get_element_count -p selector=table} 看有几张 → 写一段 JS 把每张表的
   * class 与行数打出来 → 才敢用 {@code extract_markdown} 传选择器。这一步把它并成一条命令:每张表给出
   * 序号、行列数、class、前 120 字预览、是否含图片,以及**现成的 {@code selector}({@code table >> nth=N})**
   * —— 直接把它填进 {@code extract_markdown} 的 {@code selector} 即可,不必再猜 CSS 怎么写。
   *
   * <p>
   * {@code hasImages} 值得看一眼:表格内容如果是图片(扫描件、截图),{@code extract_markdown} 转出来是空的,
   * 该走 {@code download_image} + {@code ocr_image}。
   */
  public RespBodyVo listTables(Long browserId, String frame) {
    return withInstance(browserId, inst -> {
      try {
        Frame target = frameOf(inst, frame);
        Object raw = target.evaluate("() => Array.from(document.querySelectorAll('table')).map((t, i) => ({"
            + " index: i, className: String(t.className || ''), id: t.id || '',"
            + " rows: t.rows ? t.rows.length : 0,"
            + " cols: (t.rows && t.rows.length) ? t.rows[0].cells.length : 0,"
            + " textLength: (t.innerText || '').length,"
            + " images: t.querySelectorAll('img').length,"
            + " preview: (t.innerText || '').replace(/\\s+/g, ' ').trim().slice(0, 120) }))");
        List<Kv> tables = new ArrayList<>();
        if (raw instanceof List) {
          for (Object item : (List<?>) raw) {
            if (!(item instanceof java.util.Map)) {
              continue;
            }
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) item;
            int index = map.get("index") instanceof Number ? ((Number) map.get("index")).intValue() : tables.size();
            Kv kv = Kv.by("index", index).set("selector", "table >> nth=" + index)
                .set("rows", map.get("rows")).set("cols", map.get("cols"))
                .set("textLength", map.get("textLength")).set("imageCount", map.get("images"))
                .set("preview", map.get("preview"));
            String className = stringOf(map.get("className"));
            if (className != null && !className.isEmpty()) {
              kv.set("className", className);
            }
            String id = stringOf(map.get("id"));
            if (id != null && !id.isEmpty()) {
              kv.set("id", id);
            }
            tables.add(kv);
          }
        }
        Kv data = Kv.by("count", tables.size()).set("tables", tables).set("url", inst.page.url())
            .set("title", inst.page.title());
        if (tables.isEmpty()) {
          data.set("hint", "页面上没有 <table>。内容可能是 div 布局、或者是图片/PDF —— 前者用 extract_markdown 直接转整页,"
              + "后者用 download_image + ocr_image");
        } else {
          data.set("hint", "要转某张表,把它的 selector 原样填进 extract_markdown 的 selector");
        }
        return RespBodyVo.ok(data);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("list_tables 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("list_tables 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  /** evaluate 回来的值统一成字符串(null → 空串) */
  private static String stringOf(Object value) {
    return value == null ? "" : String.valueOf(value);
  }

  public RespBodyVo scroll(Long browserId, boolean down, int numPages, Integer index) {
    return withInstance(browserId, "没有找到对应的浏览器实例：" + browserId, inst -> {
      for (int i = 0; i < numPages; i++) {
        if (index == null) {
          inst.page.keyboard().press(down ? "PageDown" : "PageUp");
        } else {
          Locator locator = resolveIndex(inst, index, "*");
          if (locator == null) {
            return RespBodyVo.fail("scroll 索引越界: " + index + indexHint(inst));
          }
          locator.evaluate("(el, down) => el.scrollBy(0, down ? window.innerHeight : -window.innerHeight)", down);
        }
      }
      return RespBodyVo.ok();
    });
  }

  /**
   * 送按键,或直接打一段文本
   *
   * <p>
   * <b>为什么两种都要收</b>:这个命令原本只走 {@code keyboard().press(keys)},于是 {@code keys:"CRCL"}
   * 这样的调用会得到 Playwright 的 {@code Unknown key: "CRCL"} —— 而调用方的意图再清楚不过:往当前焦点
   * 里打这四个字母。实测里紧接着的两条路都不好走:改叫 {@code input_text_by_selector} 需要选择器(隐藏输入框
   * 还够不着),改叫 {@code type_text} 需要**元素索引**(要先取快照)。所以这里直接按输入形态分流:
   *
   * <ul>
   * <li><b>按键</b>:单个键名({@code Enter} / {@code Escape} / {@code Tab} / {@code ArrowDown} …),
   * 或带修饰键的组合({@code Control+A} / {@code Shift+Enter} / {@code Meta+K}),走 {@code press}
   * —— 修饰键只有这条路才能表达。</li>
   * <li><b>文本</b>:其余情况(含中文、空格、标点)走 {@code type},逐字符按键,和真人打字一样会触发
   * {@code keydown/keypress/input} 事件,所以 Vue / React 这类受控输入框也认。</li>
   * </ul>
   *
   * <p>
   * 回执按分流结果给 {@code mode}({@code press} / {@code type})与 {@code keys} / {@code text},并照旧回报
   * 焦点落在谁身上 —— 文本打错地方(焦点在 {@code <body>})时 {@code focusNote} 会直接说清楚。
   */
  public RespBodyVo sendKeys(Long browserId, String keys) {
    return withInstance(browserId, inst -> {
      boolean asText = typesAsText(keys);
      try {
        if (asText) {
          inst.page.keyboard().type(keys);
        } else {
          inst.page.keyboard().press(keys);
        }
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("send_keys 失败：" + briefMessage(e.getMessage()));
      }
      // 按键**发给谁**必须回报:实测「填完标签输入框 → send_keys Enter」会悄悄什么也不做
      // (焦点已经不在那个 input 上,或者框架刚把输入框重置了),而回执只有一句 ok:true ——
      // 调用方只能靠「标签没多出来」反推,白跑一轮。把焦点元素写进回执,空操作一眼可见。
      Kv data = new Kv();
      data.set("mode", asText ? "type" : "press");
      if (asText) {
        data.set("text", keys);
      } else {
        data.set("keys", keys);
      }
      Kv focused = focusedElement(inst);
      if (focused != null) {
        data.set("focused", focused);
        if (Boolean.TRUE.equals(focused.getBoolean("isBody"))) {
          data.set("focusNote", (asText ? "这段文字" : "按键") + "发出时焦点在 <body> 上(不在任何输入控件里):"
              + "内容不会进入任何输入框 —— 先 click 目标输入框,再送字/送键");
        }
      }
      return RespBodyVo.ok(data);
    });
  }

  /**
   * Types literal text with real key events, without needing an element index.
   *
   * <p>Editors such as Ace and CodeMirror take input through a hidden textarea that snapshots do not index, so
   * type_text cannot reach them. The text is not echoed back because it may be a credential.
   */
  public RespBodyVo keyboardType(Long browserId, String text, String selector, String frame, Integer delayMs) {
    return withInstance(browserId, inst -> {
      try {
        if (selector != null && !selector.isBlank()) {
          Locator target = frameOf(inst, frame).locator(selector);
          if (target.count() == 0) {
            return RespBodyVo.fail("[ELEMENT_NOT_FOUND] keyboard_type 失败：选择器没有命中元素 " + selector);
          }
          target.first().focus();
        }
        if (delayMs != null && delayMs > 0) {
          inst.page.keyboard().type(text, new Keyboard.TypeOptions().setDelay(delayMs));
        } else {
          inst.page.keyboard().type(text);
        }
      } catch (IllegalArgumentException | PlaywrightException e) {
        return RespBodyVo.fail("keyboard_type 失败：" + briefMessage(e.getMessage()));
      }
      Kv data = Kv.by("mode", "type").set("textLength", text.length());
      Kv focused = focusedElement(inst);
      if (focused != null) {
        data.set("focused", focused);
        if (Boolean.TRUE.equals(focused.getBoolean("isBody"))) {
          data.set("focusNote", "文字发出时焦点在 <body> 上，内容不会进入任何输入框：传 selector，或先 click 目标。");
        }
      }
      return RespBodyVo.ok(data);
    });
  }

  /**
   * 这段输入该按「文本」打,还是该当「按键」按
   *
   * <p>
   * 判据是**输入形态**,不是猜意图:单键名(含 {@code F1}/{@code PageDown} 这类)与修饰键组合走按键,
   * 其余走文本。放行纯字母数字的键名是安全的 —— 那些在 Playwright 里本来就不存在,
   * 只会得到 {@code Unknown key},不如当文本用。
   */
  static boolean typesAsText(String keys) {
    if (keys == null || keys.isEmpty()) {
      return false;
    }
    if (SINGLE_KEY.matcher(keys).matches() || MODIFIER_COMBO.matcher(keys).matches()) {
      return false;
    }
    return true;
  }

  /** 功能键、编辑键、方向键、翻页键这类「键名」;只有它们才该走 press */
  private static final String KEY_NAME =
      "(?i)(Enter|Escape|Esc|Tab|Backspace|Delete|Insert|Home|End|PageUp|PageDown|ArrowUp|ArrowDown|ArrowLeft"
          + "|ArrowRight|Space|CapsLock|NumLock|ScrollLock|PrintScreen|ContextMenu|F([1-9]|1[0-2]))";

  /** 可叠加的修饰键:它们后面**必须**还有且只有一个真正的键 */
  private static final String MODIFIER = "(?i)(Control|Ctrl|Alt|Shift|Meta|Command|Cmd)";

  /** 单个键名 */
  private static final Pattern SINGLE_KEY = Pattern.compile(KEY_NAME);

  /**
   * {@code Control+A} / {@code Shift+Enter} / {@code Control+Shift+T} 这类组合
   *
   * <p>
   * 形如 {@code Control+A+B} 的**不算**组合键 —— Playwright 的 {@code press} 要的是
   * 「若干修饰键 + 恰好一个键」,多给一段只会换来一次失败。而 {@code Control} 单独出现是合法的
   * (按住修饰键),所以它是单独一条分支。
   */
  private static final Pattern MODIFIER_COMBO = Pattern.compile(
      "(?i)(" + MODIFIER + "\\+)*" + MODIFIER + "(\\+([A-Za-z0-9]|" + KEY_NAME + "))?");


  /** 当前焦点元素是谁(取证用;取不到就返回 null,绝不影响命令本身的成败) */
  private static Kv focusedElement(BrowserInstance inst) {
    try {
      Object raw = inst.page.evaluate("""
          () => {
            const el = document.activeElement;
            if (!el) return null;
            return {
              tag: el.tagName,
              id: el.id || null,
              className: typeof el.className === 'string' ? el.className.slice(0, 80) : null,
              placeholder: el.getAttribute ? el.getAttribute('placeholder') : null,
              isBody: el === document.body
            };
          }
          """);
      if (raw instanceof Map) {
        Kv kv = new Kv();
        kv.putAll((Map<?, ?>) raw);
        return kv;
      }
    } catch (PlaywrightException e) {
      // 页面正在导航/关闭时 evaluate 会抛:这只是取证,失败就算了
    }
    return null;
  }

  public RespBodyVo scrollToText(Long browserId, String text) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.locator("text=" + text).first().scrollIntoViewIfNeeded();
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("scroll_to_text 失败：" + briefMessage(e.getMessage()));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo getDropdownOptions(Long browserId, int index) {
    return withInstance(browserId, "没有找到对应的浏览器实例：" + browserId, inst -> {
      Locator locator = resolveIndex(inst, index, SELECT_SELECTOR);
      if (locator == null) {
        return RespBodyVo.fail("get_dropdown_options 索引越界: " + index + indexHint(inst));
      }
      try {
        Object options = locator.evaluate("el => Array.from(el.options).map(o => o.textContent)");
        return RespBodyVo.ok(Kv.by("options", options));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure("get_dropdown_options", e));
      }
    });
  }

  public RespBodyVo selectDropdownOption(Long browserId, int index, String text) {
    return withInstance(browserId, "没有找到对应的浏览器实例：" + browserId, inst -> {
      Locator locator = resolveIndex(inst, index, SELECT_SELECTOR);
      if (locator == null) {
        return RespBodyVo.fail("select_dropdown_option 索引越界: " + index + indexHint(inst));
      }
      try {
        locator.selectOption(new SelectOption().setLabel(text),
            new Locator.SelectOptionOptions().setTimeout(INDEX_ACTION_TIMEOUT_MS));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure("select_dropdown_option", e));
      }
      return RespBodyVo.ok();
    });
  }

  /**
   * 在浏览器当前页面执行 JavaScript
   *
   * <p>
   * body 支持三种写法:
   * <ul>
   * <li>表达式:document.title</li>
   * <li>函数:() =&gt; document.title 或 () =&gt; { ...; return value; }</li>
   * <li>语句片段:const el = document.querySelector('#kw'); return el.value;</li>
   * </ul>
   * Playwright 会对脚本求值,结果为函数时自动调用,返回值必须是 JSON 可序列化的值, DOM 元素等对象不会报错但只会返回 ref:
   * &lt;Node&gt; 这样的引用,请先转换为 outerHTML、textContent 等基本类型。
   *
   * @param browserId 浏览器实例 ID
   * @param body      需要执行的 JavaScript
   * @return 执行结果,数据位于 data.result
   */
  public RespBodyVo executeJs(Long browserId, String body) {
    return executeJs(browserId, body, null, null);
  }

  /**
   * Playwright turns a JS Error into a Java exception; serialized as is, that is a Java stack trace in the response.
   * Callers wrote JavaScript, so they get the JavaScript message back.
   */
  static Object plainJsValue(Object value, int depth) {
    if (depth > 64) {
      return value;
    }
    if (value instanceof Throwable error) {
      String message = String.valueOf(error.getMessage());
      int lineEnd = message.indexOf('\n');
      return Kv.by("error", lineEnd < 0 ? message : message.substring(0, lineEnd));
    }
    if (value instanceof Map<?, ?> map) {
      Map<Object, Object> copy = new LinkedHashMap<>();
      map.forEach((key, item) -> copy.put(key, plainJsValue(item, depth + 1)));
      return copy;
    }
    if (value instanceof List<?> list) {
      List<Object> copy = new ArrayList<>(list.size());
      list.forEach(item -> copy.add(plainJsValue(item, depth + 1)));
      return copy;
    }
    return value;
  }

  /**
   * 执行 JavaScript(bodyFile / vars 见下)
   *
   * <p>
   * 除了 {@code body} 直接写脚本,还可以用 {@code bodyFile} 从**服务端脚本目录**读脚本,再用
   * {@code vars} 注入变量——脚本里写 {@code {{name}}},服务端会替换成 JSON 编码后的值(字符串自动
   * 带引号)。这样中文、引号、换行都不用在客户端拼字符串,客户端-服务器模式下尤其省事
   * (以前为了让 PowerShell 把中文和引号原样送过来,只能把脚本一条条写成文件)。
   *
   * <p>
   * 失败时除了 {@code msg}(第一行),还会在 {@code data.error} 里给出 {@code name/message/stack},
   * 其中 stack 只保留页面自己的帧(去掉 Playwright 内部与本地路径),定位到脚本哪一行出的错。
   *
   * @param body     直接给的脚本,与 bodyFile 二选一(body 优先)
   * @param bodyFile 脚本文件路径,相对「脚本目录」(默认 {@code <工作目录>/scripts/js},可用配置项
   *                 {@code browser.js.dir} 改);不许跳出该目录
   * @param vars     注入脚本的变量,脚本里用 {@code {{key}}} 引用
   */
  public RespBodyVo executeJs(Long browserId, String body, String bodyFile, JSONObject vars) {
    return executeJs(browserId, body, bodyFile, vars, null);
  }

  /**
   * 同上,额外支持在指定的 frame 里执行
   *
   * <p>
   * <b>为什么要在 frame 里执行</b>:跨域 iframe 里 {@code page.evaluate} 是够不着的 —— 它在顶层文档执行,
   * {@code document.querySelector} 穿不透 iframe。而「找到主站发 token 的接口、用同源 XHR 现取一个未被
   * 消费的 token,再把它当顶层页面打开」这类绕过手法,恰恰必须在**那个 frame 的文档里**发请求。传
   * {@code frame} 即可(序号见 {@code list_frames},或写 URL/name 子串)。
   *
   * <p>
   * <b>会不会 await Promise</b>:会。Playwright 的求值语义是「返回值是 Promise 就等它 settle,是函数就先调用
   * 再等」,所以 {@code async () =&gt; { const r = await fetch(...); return r.json(); }} 能直接拿到结果,
   * 不需要用已废弃的同步 XHR 绕。回执里的 {@code data.awaited} 会说明这次是不是等了 Promise。
   *
   * @param frame frame 序号或 URL/name 子串;为空表示主 frame
   */
  public RespBodyVo executeJs(Long browserId, String body, String bodyFile, JSONObject vars, String frame) {
    return executeJs(browserId, body, bodyFile, vars, frame, null);
  }

  /**
   * 同上,外加按次覆盖的时间预算({@code timeoutMs},见 {@link #KEY_EVAL_TIMEOUT})
   *
   * <p>
   * 页内兜底超时({@link #withEvalTimeout})靠它取值:没传用配置,传 {@code 0} 表示这一次不限制。
   * 之所以要能按次覆盖:确实存在「就是要等一个很慢的接口」的脚本,把上限焊死在配置里会把它判死;
   * 而把默认值放大又会让卡死的脚本拖更久 —— 交给最清楚这一次要跑多久的调用方。
   */
  public RespBodyVo executeJs(Long browserId, String body, String bodyFile, JSONObject vars, String frame,
      Integer timeoutMs) {
    return withInstance(browserId, inst -> {
      Frame target;
      try {
        target = frameOf(inst, frame);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("execute_js 失败：" + e.getMessage());
      }
      String raw = body;
      if ((raw == null || raw.isBlank()) && bodyFile != null && !bodyFile.isBlank()) {
        String fromFile = readScriptFile(bodyFile);
        if (fromFile == null) {
          return RespBodyVo.fail("execute_js 失败：读不到脚本文件 " + bodyFile
              + "（只允许读脚本目录下的文件,见 get_config 的 jsDir）");
        }
        raw = fromFile;
      }
      if (raw == null || raw.isBlank()) {
        return RespBodyVo.fail("execute_js 需要 body 或 bodyFile");
      }
      long evalBudget = (long) evalTimeoutMs(timeoutMs);
      String script = normalizeToFunction(applyVars(raw, vars));
      // 「脚本长什么样」与「怎么执行」分开报:scriptPreview 给的是包装前的用户脚本,
      // 否则排查时看到的是 Promise.race 那层壳,反而认不出自己写的东西。
      String scriptPreview = truncate(script, 400);
      String executable = withEvalTimeout(script, evalBudget);
      try {
        Object result = plainJsValue(target.evaluate(executable), 0);
        Kv data = Kv.by("result", result);
        if (vars != null && !vars.isEmpty()) {
          data.set("varsApplied", new ArrayList<>(vars.keySet()));
        }
        if (frame != null && !frame.isBlank()) {
          data.set("frame", frame).set("frameUrl", safeFrameUrl(target));
        }
        // 「到底等没等 Promise」以前只能靠猜,于是有人退回同步 XHR 来规避。这里如实回报
        data.set("awaited", true);
        if (result == null && !RETURN_STATEMENT.matcher(raw).find()) {
          data.set("hint", "The script produced no value (null). To read one, use return or end with an expression.");
        }
        // 生效的时间预算一并报出来:排查「为什么这次 60 秒就断了」时不用再去翻配置
        data.set("evalTimeoutMs", evalBudget);
        return RespBodyVo.ok(data);
      } catch (PlaywrightException e) {
        String message = briefMessage(e.getMessage());
        // 页内兜底超时:脚本可能只跑了一半,严格来说「结果未知」,不能当成可以随手重发的普通失败
        if (message.contains(EVAL_TIMEOUT_SENTINEL)) {
          String text = "execute_js 超时：" + evalBudget + " 毫秒内脚本没有结束"
              + "（[" + ActionError.EVAL_TIMEOUT + "] 结果未知：脚本可能仍在页面里继续执行，也可能只改了一半状态）";
          RespBodyVo failure = RespBodyVo.fail(text);
          failure.setData(Kv.by("errorCode", ActionError.EVAL_TIMEOUT).set("retryable", false)
              .set("outcomeUnknown", true).set("evalTimeoutMs", evalBudget)
              .set("scriptPreview", scriptPreview).set("scriptLength", script.length())
              .set("hint", "不要直接重发（等于再执行一次）。先用 get_browser_state / diff_dom_text 确认页面状态；"
                  + "确实要跑更久就把这次调用的 timeoutMs 调大，或改 browser.eval.timeoutMs（0 = 不限制）"));
          return failure;
        }
        log.error("execute_js 执行失败,id:{},script:{},error:{}", browserId, scriptPreview, message, e);
        RespBodyVo failure = RespBodyVo.fail("执行 JavaScript 失败：" + message);
        Kv detail = Kv.by("error", scriptError(e)).set("scriptPreview", scriptPreview)
            .set("scriptLength", script.length());
        // A syntax error is raised while parsing, before any of the script runs.
        if (message.startsWith("SyntaxError")) {
          detail.set("errorCode", "SCRIPT_SYNTAX_ERROR").set("actionExecuted", false).set("actionStatus", "not-started");
        }
        // 「脚本被截断」是 Windows 上最常见的一类假故障:多行脚本经 cmd/PowerShell 传参时被吃掉,
        // 到服务端的只剩第一行,报错却是语法级的 "Unexpected end of input" —— 只说语法,人根本想不到
        // 是传输层把脚本切了。这里直接说破,并给出传文件的写法
        if (looksTruncatedScript(message)) {
          detail.set("hint", "脚本像是被截断了(报的是 " + message + "):多行脚本走命令行时可能只到了第一行。"
              + "改用文件传:服务端把脚本放进 scripts/js 目录后传 bodyFile,或客户端用 js @脚本.js");
        }
        failure.setData(detail);
        return failure;
      }
    });
  }

  /**
   * 这是「脚本被截断」而不是「脚本写错了」吗
   *
   * <p>
   * 只看语法级的那几个特征串:未预期的结尾、未闭合的字符串/括号/模板。它们同时也是「多行参数被
   * shell 吃掉」的典型表现,所以值得专门提示一句。
   */
  static boolean looksTruncatedScript(String message) {
    if (message == null) {
      return false;
    }
    String lower = message.toLowerCase(java.util.Locale.ROOT);
    return lower.contains("unexpected end of input") || lower.contains("unterminated");
  }

  /**
   * 从 Playwright 的报错里拆出脚本自己的错误信息
   *
   * <p>
   * Playwright 的异常文本里带着页面侧的 JS 栈,但混着它自己的帧和本机路径。这里只留
   * {@code name/message} 与页面帧(形如 {@code at ... (https://站点/...js:1:234)})。
   */
  private static Kv scriptError(PlaywrightException e) {
    String raw = e.getMessage() == null ? "" : e.getMessage();
    String name = null;
    String message = null;
    java.util.regex.Matcher head = Pattern.compile("([A-Za-z]*Error):\\s*([^\\n]*)").matcher(raw);
    if (head.find()) {
      name = head.group(1);
      message = head.group(2).trim();
    }
    List<String> frames = new ArrayList<>();
    java.util.regex.Matcher frame = Pattern.compile("at [^\\n]*").matcher(raw);
    while (frame.find() && frames.size() < 12) {
      String line = frame.group().trim();
      // 只保留页面自己的帧:带 URL 的;Playwright 内部帧(本地路径)丢掉
      if (line.contains("://")) {
        frames.add(truncate(line, 240));
      }
    }
    Kv error = Kv.by("name", name).set("message", message == null ? briefMessage(raw) : message);
    if (!frames.isEmpty()) {
      error.set("stack", frames);
    }
    return error;
  }

  /** 脚本目录:默认 <工作目录>/scripts/js,可用 browser.js.dir 覆盖 */
  private static Path scriptDir() {
    String configured = ChromeBrowser.config(KEY_JS_DIR);
    Path dir = configured == null || configured.isBlank() ? Paths.get("scripts", "js") : Paths.get(configured.trim());
    return dir.toAbsolutePath().normalize();
  }

  /** 读脚本文件;只允许读脚本目录下的文件(防越权读任意文件) */
  private static String readScriptFile(String bodyFile) {
    try {
      Path base = scriptDir();
      Path target = base.resolve(bodyFile).normalize();
      if (!target.startsWith(base) || !Files.isRegularFile(target)) {
        return null;
      }
      return Files.readString(target, StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /**
   * 把 {@code {{key}}} 替换成 JSON 编码后的变量值
   *
   * <p>
   * 用 JSON 编码(而不是裸拼)是有意的:字符串会自带引号并正确转义,中文/引号/换行都不用调用方操心;
   * 数字、布尔、数组、对象也都能直接塞进脚本。
   *
   * <p>
   * 两种写法:裸 {@code {{key}}}(如 {@code var n = {{n}};})与连引号的 {@code "{{key}}"}
   * (如 {@code querySelector("{{sel}}")})。**连引号的那种要先替换**,否则会留下 {@code ""值""} 这种坏脚本。
   */
  static String applyVars(String body, JSONObject vars) {
    if (body == null || vars == null || vars.isEmpty() || body.indexOf("{{") < 0) {
      return body;
    }
    String result = body;
    for (String key : vars.keySet()) {
      Object value = vars.get(key);
      String encoded = value == null ? "null" : JSON.toJSONString(value);
      result = result.replace("\"{{" + key + "}}\"", encoded).replace("{{" + key + "}}", encoded);
    }
    return result;
  }

  /**
   * 语句片段(包含 return 的代码)包装成箭头函数,其它情况保持原样交给 Playwright 求值
   */
  static String normalizeScript(String body) {
    String script = body.trim();
    if (FUNCTION_LIKE.matcher(script).find() || !RETURN_STATEMENT.matcher(script).find()) {
      return script;
    }
    return "() => {" + script + "}";
  }

  /**
   * 页内兜底超时的哨兵
   *
   * <p>它必须是个**不可能与用户脚本撞车**的字符串:{@link ActionError#code} 用文本包含来判断错误码,
   * 用户脚本自己抛出的异常不该被误判成「脚本超时」。同时它要出现在 Playwright 的异常文本里,
   * 这样即使异常经过了驱动层,也能被认出来。
   */
  static final String EVAL_TIMEOUT_SENTINEL = "__DSB_EVAL_TIMEOUT__";

  /**
   * 把三种形状的脚本统一成**函数**,便于外面再包一层超时
   *
   * <p>和 {@link #normalizeScript} 的区别:{@code normalizeScript} 保持表达式的原样(Playwright 自己能
   * 求值表达式),而包超时需要「一定能被 then(...) 调用」,所以表达式也要变成 {@code () => (表达式)}。
   * 三者对应关系(与 normalizeScript 的判据一致,不另立一套):
   *
   * <ul>
   * <li>函数式({@code () => …} / {@code function …}):原样;</li>
   * <li>含 {@code return} 的语句片段:{@code () => { … }};</li>
   * <li>表达式:{@code () => ( 表达式 )},只去掉结尾多余的分号。</li>
   * </ul>
   */
  static String normalizeToFunction(String body) {
    String script = body.trim();
    if (FUNCTION_LIKE.matcher(script).find()) {
      return script;
    }
    String arrow = AWAIT_KEYWORD.matcher(script).find() ? "async () => " : "() => ";
    if (RETURN_STATEMENT.matcher(script).find()) {
      return arrow + "{" + script + "}";
    }
    String expression = script;
    while (expression.endsWith(";")) {
      expression = expression.substring(0, expression.length() - 1).trim();
    }
    // Several statements without a return: the value is the last one's, as in a console.
    // Wrapping them as one expression is a syntax error, which used to come back as a bare null.
    int last = lastTopLevelStatement(expression);
    if (last > 0) {
      String tail = expression.substring(last).trim();
      String head = expression.substring(0, last);
      if (STATEMENT_KEYWORD.matcher(tail).find()) {
        return arrow + "{" + expression + "}";
      }
      return arrow + "{" + head + " return (" + tail + ");}";
    }
    if (STATEMENT_KEYWORD.matcher(expression).find()) {
      return arrow + "{" + expression + "}";
    }
    return arrow + "(" + expression + ")";
  }

  /** A top-level statement that cannot be returned as a value. */
  private static final Pattern STATEMENT_KEYWORD = Pattern.compile(
      "^(const|let|var|if|for|while|do|switch|try|throw|function|class|import|export|break|continue)\\b|^\\{");

  /** Top-level await needs an async wrapper. */
  private static final Pattern AWAIT_KEYWORD = Pattern.compile("(^|[^\\w$.])await\\b");

  /**
   * Start index of the last statement after a top-level semicolon, or -1 when the script is a
   * single statement. Strings, template literals, comments and brackets are skipped; a regular
   * expression literal holding a semicolon is not recognized and leaves the script as one statement
   * at worst, which reports a syntax error as before.
   */
  static int lastTopLevelStatement(String script) {
    int depth = 0;
    int last = -1;
    // Whether code, not just whitespace or comments, follows the last top-level semicolon.
    boolean codeAfter = false;
    for (int i = 0; i < script.length(); i++) {
      char c = script.charAt(i);
      if (c == '/' && i + 1 < script.length() && script.charAt(i + 1) == '/') {
        int end = script.indexOf('\n', i);
        i = end < 0 ? script.length() : end;
        continue;
      }
      if (c == '/' && i + 1 < script.length() && script.charAt(i + 1) == '*') {
        int end = script.indexOf("*/", i + 2);
        i = end < 0 ? script.length() : end + 1;
        continue;
      }
      if (Character.isWhitespace(c)) {
        continue;
      }
      if (c == ';' && depth == 0) {
        last = i + 1;
        codeAfter = false;
        continue;
      }
      codeAfter = true;
      if (c == '\'' || c == '"' || c == '`') {
        i = skipQuoted(script, i, c);
      } else if (c == '(' || c == '[' || c == '{') {
        depth++;
      } else if (c == ')' || c == ']' || c == '}') {
        depth = Math.max(0, depth - 1);
      }
    }
    return last > 0 && codeAfter ? last : -1;
  }

  private static int skipQuoted(String script, int start, char quote) {
    for (int i = start + 1; i < script.length(); i++) {
      char c = script.charAt(i);
      if (c == '\\') {
        i++;
      } else if (c == quote) {
        return i;
      }
    }
    return script.length();
  }

  /**
   * 给脚本包一层**页内**超时兜底
   *
   * <p>
   * <b>为什么不能只靠 Playwright 的超时</b>:实测 2026-10-05 在真服务上,一个 40 秒后才 resolve 的
   * Promise 能正常返回(名义上的 30 秒默认超时没生效),一个永不 resolve 的 Promise 挂过 120 秒
   * 仍无响应 —— 也就是说 {@code page.evaluate} 在 {@code awaitPromise} 上是**没有上限**的。
   * 所以这里在页面里放一个定时器,用 {@code Promise.race} 跟脚本赛跑:只要页面的 JS 还能跑,
   * evaluate 就一定会 settle,不会把命令和调用方一起挂死。
   *
   * <p>
   * 定时器在 finally 里清掉,免得每次调用都在页面上留一个待触发的 timer。
   *
   * @param fn        已经由 {@link #normalizeToFunction} 统一成函数的脚本
   * @param timeoutMs 毫秒;{@code <= 0} 表示不限制,原样返回
   */
  static String withEvalTimeout(String fn, long timeoutMs) {
    if (timeoutMs <= 0) {
      return fn;
    }
    // 先求值再判断「是不是函数」,而不是直接 .then(fn):
    //   fn 是函数字面量   → 取到的就是函数,调用它;
    //   fn 是**已调用的表达式**(如 (() => 42)() 或 ({a:1}).a) → 取到的是值,直接用它。
    // 直接写 .then(fn) 会在后一种情况下踩坑:then 收到非函数参数会**静默忽略**,脚本的返回值变成
    // undefined(脚本的副作用照跑,结果是空的 —— 实测在插件的包装层上就踩过这个坑,
    // 「函数字面量优先」的判据同样会把 (() => {...})() 判成函数)。
    return "async () => {\n"
        + "  let __dsbTimer = 0;\n"
        + "  const __dsbTimeout = new Promise((_, __dsbReject) => {\n"
        + "    __dsbTimer = setTimeout(() => __dsbReject(new Error('" + EVAL_TIMEOUT_SENTINEL
        + "')), " + timeoutMs + ");\n"
        + "  });\n"
        + "  try {\n"
        + "    const __dsbTarget = (" + fn + ");\n"
        + "    const __dsbWork = Promise.resolve().then(() =>\n"
        + "      (typeof __dsbTarget === 'function' ? __dsbTarget() : __dsbTarget));\n"
        + "    return await Promise.race([__dsbWork, __dsbTimeout]);\n"
        + "  } finally {\n"
        + "    clearTimeout(__dsbTimer);\n"
        + "  }\n"
        + "}";
  }

  /**
   * Playwright 抛出的脚本异常带有完整调用栈和本地路径,这里只保留 message 的第一行返回给客户端
   */
  public static String briefMessage(String message) {
    if (message == null) {
      return "未知错误";
    }
    String brief = message;
    int start = brief.indexOf("message='");
    if (start >= 0) {
      start += "message='".length();
      int end = brief.indexOf('\n', start);
      brief = end > start ? brief.substring(start, end) : brief.substring(start);
    } else {
      int end = brief.indexOf('\n');
      if (end > 0) {
        brief = brief.substring(0, end);
      }
    }
    brief = brief.trim();
    // fastjson 的异常信息结尾会带上库版本号,对外没必要暴露
    int versionAt = brief.indexOf("fastjson-version");
    if (versionAt > 0) {
      brief = brief.substring(0, versionAt).trim();
      brief = brief.endsWith(",") ? brief.substring(0, brief.length() - 1).trim() : brief;
    }
    return brief.isEmpty() ? "未知错误" : brief;
  }

  // ==================== 导航 ====================

  public RespBodyVo goForward(Long browserId) {
    return withInstance(browserId, inst -> {
      String before = inst.page.url();
      Response rsp;
      try {
        rsp = inst.page.goForward();
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("go_forward 失败：" + briefMessage(e.getMessage()));
      }
      String after = inst.page.url();
      if (after.equals(before)) {
        return RespBodyVo.fail("无法前进：没有可用历史记录");
      }
      return RespBodyVo.ok(Kv.by("status", rsp == null ? 0 : rsp.status()).set("url", after));
    });
  }

  public RespBodyVo reload(Long browserId) {
    return withInstance(browserId, inst -> {
      Response rsp;
      try {
        rsp = inst.page.reload();
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("reload 失败：" + briefMessage(e.getMessage()));
      }
      return RespBodyVo.ok(Kv.by("status", rsp == null ? 0 : rsp.status()));
    });
  }

  public RespBodyVo getUrl(Long browserId) {
    return withInstance(browserId, inst -> {
      return RespBodyVo.ok(Kv.by("url", inst.page.url()));
    });
  }

  public RespBodyVo getTitle(Long browserId) {
    return withInstance(browserId, inst -> {
      Page page = inst.page;
      String title = safeTitle(page);
      inst.observePage(page, safeUrl(page), title);
      return RespBodyVo.ok(Kv.by("title", title));
    });
  }

  /**
   * 当前页面在哪 —— 只给**失败回执**用
   *
   * <p>
   * 失败回执里没有地址,调用方就没法判断"这条命令到底动没动页面"。实测最典型的一次:
   * {@code go_to_url} 连试 3 次都报 Playwright 事件分发的伪故障,而地址栏其实早就到了目标
   * ({@code http} 被站点跳成了 {@code https}) —— 回执里只有一句"失败",只能再补一次 {@code get_url}
   * 才知道真相。地址与标题本来就唾手可得,没有理由不带上。
   *
   * <p>
   * 读不到时返回空 Kv(页面正在导航、任务已关闭都可能读不到):它只是附加信息,绝不能因为读它
   * 把一条失败回执变成异常。
   */
  public Kv pageContext(Long browserId) {
    Kv kv = new Kv();
    BrowserInstance inst = INSTANCES.get(browserId);
    if (inst == null || inst.page == null) {
      return kv;
    }
    String url = safeUrl(inst);
    if (url != null && !url.isEmpty()) {
      kv.set("urlAfter", url);
    }
    String title = safeTitle(inst.page);
    if (title != null && !title.isEmpty()) {
      kv.set("titleAfter", title);
    }
    return kv;
  }

  // ==================== 按索引操作元素 ====================

  public RespBodyVo doubleClickElementByIndex(Long browserId, int index) {
    return doubleClickElementByIndex(browserId, index, null);
  }

  public RespBodyVo doubleClickElementByIndex(Long browserId, int index, String mode) {
    return clickLike(browserId, index, "double_click_element_by_index",
        (locator) -> locator.dblclick(new Locator.DblclickOptions().setTimeout(actionTimeoutMs())), true, mode);
  }

  public RespBodyVo hoverElementByIndex(Long browserId, int index) {
    return clickLike(browserId, index, "hover_element_by_index",
        (locator) -> locator.hover(new Locator.HoverOptions().setTimeout(actionTimeoutMs())));
  }

  public RespBodyVo focusElementByIndex(Long browserId, int index) {
    return clickLike(browserId, index, "focus_element_by_index",
        (locator) -> locator.focus(new Locator.FocusOptions().setTimeout(actionTimeoutMs())));
  }

  public RespBodyVo checkElementByIndex(Long browserId, int index) {
    return checkElementByIndex(browserId, index, null);
  }

  /**
   * 勾选复选框
   *
   * <p>
   * {@code mode=auto} 时原生 {@code check()} 超时会自动降级为 JS 派发事件(ant-design 的表格行勾选
   * 就属于这类:点上去有反应,可操作性检查却一直不满足)。
   */
  public RespBodyVo checkElementByIndex(Long browserId, int index, String mode) {
    return clickLike(browserId, index, "check_element_by_index",
        (locator) -> locator.check(new Locator.CheckOptions().setTimeout(actionTimeoutMs())), false, mode);
  }

  public RespBodyVo uncheckElementByIndex(Long browserId, int index) {
    return uncheckElementByIndex(browserId, index, null);
  }

  public RespBodyVo uncheckElementByIndex(Long browserId, int index, String mode) {
    return clickLike(browserId, index, "uncheck_element_by_index",
        (locator) -> locator.uncheck(new Locator.UncheckOptions().setTimeout(actionTimeoutMs())), false, mode);
  }

  /** 不清空原内容,逐字输入 */
  public RespBodyVo typeText(Long browserId, int index, String text) {
    return withInstance(browserId, inst -> {
      Locator locator = locatorOf(inst, index);
      if (locator == null) {
        return RespBodyVo.fail("type_text 索引越界: " + index + indexHint(inst));
      }
      try {
        requireEditable(locator);
        locator.pressSequentially(text, new Locator.PressSequentiallyOptions().setTimeout(actionTimeoutMs()));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure("type_text", e));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo dragElementByIndex(Long browserId, int index, int targetIndex) {
    return withInstance(browserId, inst -> {
      Locator from = locatorOf(inst, index);
      if (from == null) {
        return RespBodyVo.fail("drag_element_by_index 源索引越界: " + index + indexHint(inst));
      }
      Locator to = locatorOf(inst, targetIndex);
      if (to == null) {
        return RespBodyVo.fail("drag_element_by_index 目标索引越界: " + targetIndex + indexHint(inst));
      }
      try {
        from.dragTo(to, new Locator.DragToOptions().setTimeout(INDEX_ACTION_TIMEOUT_MS));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure("drag_element_by_index", e));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo keyDown(Long browserId, String keys) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.keyboard().down(keys);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("key_down 失败：" + briefMessage(e.getMessage()));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo keyUp(Long browserId, String keys) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.keyboard().up(keys);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("key_up 失败：" + briefMessage(e.getMessage()));
      }
      return RespBodyVo.ok();
    });
  }

  // ==================== 读取元素信息 ====================

  /**
   * 读元素文字;并且顺手回答「为什么读不到」
   *
   * <p>
   * 原生语义是 {@code locator.innerText()},所以**只认真正的文字节点**。实测里踩得最狠的一类误判是
   * 图表与地图:坐标轴、刻度、十字线浮标全是画在 {@code <canvas>} 上的像素,元素本身一个文字节点都没有
   * —— {@code innerText} 返回空串或 {@code "∅"},而页面上明明写着字。调用方看到空值的第一反应是
   * 「选择器错了」或「页面没加载完」,于是反复重试、换选择器,全都白费。
   *
   * <p>
   * <b>为什么这个命令也要收 {@code selector}</b>:canvas 通常**不进快照**(它不可交互,拿不到索引),
   * 于是「按索引读文字」这条唯一的入口恰好够不着最需要诊断的那种元素。补上按选择器定位之后,
   * {@code get_element_text} 才能回答「这个 canvas 里到底有没有文字」。
   *
   * <p>
   * 传 {@code canvasOnly:true} 时,读不到文字就再问一句「这里是不是基本只有 canvas」,是的话在回执里给
   * {@code canvasOnly:true} 与 {@code hint},把话说明白:这块内容要用像素手段取(截图 + 本机 OCR),
   * 或改用页面上**同时存在文字**的地方(图表旁边往往有图例/数据面板,那里是真 DOM 文字)。
   *
   * @param index     元素索引(来自 {@code get_browser_state});与 {@code selector} 二选一
   * @param selector  CSS 选择器;与 {@code index} 二选一,对 canvas 这类不进快照的元素尤其有用
   * @param frame     {@code selector} 在跨域 iframe 里时传(序号见 {@code list_frames},或 URL/name 子串)
   */
  public RespBodyVo getElementText(Long browserId, Integer index, String selector, Boolean canvasOnly,
      String frame) {
    return withInstance(browserId, inst -> {
      if ((selector == null || selector.isBlank()) && index == null) {
        return RespBodyVo.fail("get_element_text 需要 index 或 selector 之一");
      }
      Locator locator;
      String target;
      if (selector != null && !selector.isBlank()) {
        try {
          locator = locatorIn(inst, frame, selector);
        } catch (IllegalArgumentException e) {
          return RespBodyVo.fail("get_element_text 失败：" + e.getMessage());
        }
        int count = locator.count();
        if (count == 0) {
          return RespBodyVo.fail("get_element_text 没匹配到元素: 选择器 " + selector + frameSuffix(frame));
        }
        target = "选择器 " + selector + frameSuffix(frame);
      } else {
        locator = locatorOf(inst, index);
        if (locator == null) {
          return RespBodyVo.fail("get_element_text 索引越界: " + index + indexHint(inst));
        }
        target = "index=" + index;
      }
      Kv data = new Kv();
      data.set("target", target);
      String text;
      try {
        text = locator.innerText();
        data.set("text", text);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure("get_element_text", e));
      }
      if (Boolean.TRUE.equals(canvasOnly) && (text == null || text.isBlank())) {
        Boolean onlyCanvas = null;
        try {
          Object raw = locator.evaluate("el => { if (!el.querySelector) return null;"
              + " const canvases = el.tagName === 'CANVAS' ? [el] : Array.from(el.querySelectorAll('canvas'));"
              + " if (!canvases.length) return false;"
              + " const textish = Array.from(el.querySelectorAll('*')).filter(n => n.children.length === 0"
              + " && (n.textContent || '').trim().length > 0).length;"
              + " return textish === 0; }");
          onlyCanvas = raw instanceof Boolean ? (Boolean) raw : null;
        } catch (PlaywrightException e) {
          // 诊断取不到不算失败:文字那一段已经如实返回了
          onlyCanvas = null;
        }
        if (onlyCanvas != null) {
          data.set("canvasOnly", onlyCanvas);
          if (Boolean.TRUE.equals(onlyCanvas)) {
            data.set("hint", "这个元素里的内容画在 <canvas> 上(图表 / 地图 / 看板),没有文字节点:"
                + "innerText 必然是空的。改走像素手段(截图后用 OCR),"
                + "或去读同一页面上**同时是文字**的地方(图例、数据面板、十字线浮标对应的 DOM 文本)");
          }
        }
      }
      return RespBodyVo.ok(data);
    });
  }

  public RespBodyVo getElementText(Long browserId, int index) {
    return getElementText(browserId, Integer.valueOf(index), null, Boolean.FALSE, null);
  }

  public RespBodyVo getElementHtml(Long browserId, int index) {
    return read(browserId, index, "get_element_html", "html", (locator) -> locator.innerHTML());
  }

  public RespBodyVo getElementValue(Long browserId, int index) {
    return read(browserId, index, "get_element_value", "value", (locator) -> locator.inputValue());
  }

  public RespBodyVo getElementAttribute(Long browserId, int index, String name) {
    return read(browserId, index, "get_element_attribute", "value", (locator) -> locator.getAttribute(name));
  }

  /**
   * 看一个元素到底挂了哪些事件监听器
   *
   * <p>
   * 「这个元素有没有挂事件」是 SPA 自动化的**基础诊断信息**,以前只能靠手写 {@code execute_js} 去摸
   * ({@code el._vei} 之类)。它直接回答的是最贵的那个坑:{@code upload_file} / {@code input_text} 报了成功、
   * 页面却毫无反应 —— 根因往往不是选择器错了,而是**这个 input 根本没人监听**,JS 派发的事件到不了框架的
   * handler。
   *
   * <p>
   * 判定依据与三态语义见 {@link ListenerProbe#probe}。返回 {@code data.found} 为 false 时说明定位没命中,
   * 其余字段才有意义。
   *
   * @param index    元素索引(来自 {@code get_browser_state});与 {@code selector} 二选一
   * @param selector CSS 选择器;与 {@code index} 二选一
   * @param frame    {@code selector} 在跨域 iframe 里时传(序号见 {@code list_frames},或 URL/name 子串)
   */
  public RespBodyVo getElementListeners(Long browserId, Integer index, String selector, String frame) {
    return withInstance(browserId, inst -> {
      if ((selector == null || selector.isBlank()) && index == null) {
        return RespBodyVo.fail("get_element_listeners 需要 index 或 selector 之一");
      }
      Locator locator;
      String target;
      if (selector != null && !selector.isBlank()) {
        try {
          locator = locatorIn(inst, frame, selector);
        } catch (IllegalArgumentException e) {
          return RespBodyVo.fail("get_element_listeners 失败：" + e.getMessage());
        }
        target = "selector=" + selector + frameSuffix(frame);
      } else {
        locator = locatorOf(inst, index);
        target = "index=" + index;
        if (locator == null) {
          return RespBodyVo.fail("get_element_listeners 索引越界: " + index + indexHint(inst));
        }
      }
      Kv probe;
      Frame probeFrame = null;
      String elementScript;
      try {
        if (locator.count() == 0) {
          return RespBodyVo.ok(Kv.by("found", false).set("target", target)
              .set("note", "没找到这个元素:选择器/索引可能已经过期,重新 get_browser_state 再试"));
        }
        // CDP 的权威探测需要 frame 与本元素的解析表达式;拿不到就退回启发式,并把结论标成「未知」
        if (selector != null && !selector.isBlank()) {
          probeFrame = frame == null || frame.isBlank() ? inst.page.mainFrame() : frameOf(inst, frame);
        } else {
          probeFrame = frameForIndex(inst, inst.domState, index);
          if (probeFrame == null) {
            probeFrame = inst.page.mainFrame();
          }
        }
        elementScript = elementResolveScript(inst, index, selector);
        probe = ListenerProbe.probe(locator, probeFrame, elementScript);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("get_element_listeners 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("get_element_listeners 失败：" + briefMessage(e.getMessage()));
      }
      if (!Boolean.TRUE.equals(probe.getBoolean("found"))) {
        return RespBodyVo.ok(Kv.by("found", false).set("target", target)
            .set("note", "没找到这个元素:选择器/索引可能已经过期,重新 get_browser_state 再试"));
      }
      Kv data = Kv.by("found", true).set("target", target).set(probe);
      String note = ListenerProbe.note(probe);
      if (note != null) {
        data.set("note", note);
      }
      return RespBodyVo.ok(data);
    });
  }

  public RespBodyVo getElementCount(Long browserId, String selector) {
    return getElementCount(browserId, selector, null);
  }

  /** 同上,{@code frame} 非空时只数指定 frame 里的命中(跨域 iframe 里的元素在主文档里数不到) */
  public RespBodyVo getElementCount(Long browserId, String selector, String frame) {
    return withInstance(browserId, inst -> {
      try {
        return RespBodyVo.ok(Kv.by("count", frameOf(inst, frame).locator(selector).count()));
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("get_element_count 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("get_element_count 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  public RespBodyVo getElementBox(Long browserId, int index) {
    return withInstance(browserId, inst -> {
      Locator locator = locatorOf(inst, index);
      if (locator == null) {
        return RespBodyVo.fail("get_element_box 索引越界: " + index + indexHint(inst));
      }
      try {
        BoundingBox box = locator.boundingBox();
        if (box == null) {
          return RespBodyVo.fail("get_element_box 失败：元素不可见或没有布局信息");
        }
        return RespBodyVo.ok(Kv.by("x", box.x).set("y", box.y).set("width", box.width).set("height", box.height));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure("get_element_box", e));
      }
    });
  }

  // ==================== 元素状态 ====================

  public RespBodyVo isVisible(Long browserId, int index) {
    return isVisible(browserId, Integer.valueOf(index), null, null);
  }

  /**
   * 元素现在可不可见;{@code index} 与 {@code selector} 二选一
   *
   * <p>
   * <b>为什么这一族也要收 {@code selector}</b>:以前只有 {@code index} 这一条路,而「元素有没有索引」
   * 取决于它在不在视口内、快照给没给它编号 —— 偏偏「这个按钮现在能不能点」正是**不想读整页快照**时
   * 才问的问题。实测(2026-10-01)一个批次里 {@code get_element_text} 传 {@code selector} 成功,
   * 紧跟的 {@code is_enabled} 传 {@code selector} 却回「缺少参数 index」,同一族命令两套参数规则。
   * 现在这三个与 {@code get_element_text} / {@code get_element_listeners} 同形。
   *
   * @param frame {@code selector} 在跨域 iframe 里时传(序号见 {@code list_frames},或 URL/name 子串)
   */
  public RespBodyVo isVisible(Long browserId, Integer index, String selector, String frame) {
    return readState(browserId, index, selector, frame, "is_visible", "visible", (locator) -> locator.isVisible());
  }

  public RespBodyVo isEnabled(Long browserId, int index) {
    return isEnabled(browserId, Integer.valueOf(index), null, null);
  }

  /** 元素现在可不可以用(禁用/只读不算);{@code index} 与 {@code selector} 二选一,见 {@link #isVisible} */
  public RespBodyVo isEnabled(Long browserId, Integer index, String selector, String frame) {
    return readState(browserId, index, selector, frame, "is_enabled", "enabled", (locator) -> locator.isEnabled());
  }

  public RespBodyVo isChecked(Long browserId, int index) {
    return isChecked(browserId, Integer.valueOf(index), null, null);
  }

  /** 复选框/单选框现在有没有被勾上;{@code index} 与 {@code selector} 二选一,见 {@link #isVisible} */
  public RespBodyVo isChecked(Long browserId, Integer index, String selector, String frame) {
    return readState(browserId, index, selector, frame, "is_checked", "checked", (locator) -> locator.isChecked());
  }

  /**
   * 读元素状态类命令的统一入口:{@code index} 与 {@code selector} 二选一
   *
   * <p>与只认索引的 {@link #read} 并列存在,而不是把它改掉 —— {@code get_element_html} /
   * {@code get_element_value} 这些仍走 {@code read},两者的差别只在「要不要收 selector」。
   */
  private RespBodyVo readState(Long browserId, Integer index, String selector, String frame, String action,
      String key, Function<Locator, Object> reader) {
    return withInstance(browserId, inst -> {
      if ((selector == null || selector.isBlank()) && index == null) {
        return RespBodyVo.fail(action + " 需要 index 或 selector 之一");
      }
      Locator locator;
      String target;
      if (selector != null && !selector.isBlank()) {
        try {
          locator = locatorIn(inst, frame, selector);
        } catch (IllegalArgumentException e) {
          return RespBodyVo.fail(action + " 失败：" + e.getMessage());
        }
        if (locator.count() == 0) {
          return RespBodyVo.fail(action + " 没匹配到元素: 选择器 " + selector + frameSuffix(frame));
        }
        target = "选择器 " + selector + frameSuffix(frame);
      } else {
        locator = locatorOf(inst, index);
        if (locator == null) {
          return RespBodyVo.fail(action + " 索引越界: " + index + indexHint(inst));
        }
        target = "index=" + index;
      }
      try {
        return RespBodyVo.ok(Kv.by(key, reader.apply(locator)).set("target", target));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(actionFailure(action, e));
      }
    });
  }

  // ==================== 按选择器/文本/语义定位 ====================

  /**
   * 按选择器点击
   *
   * <p>
   * 点完如果弹出了新页签就自动切过去(并带到最前),否则留在原页签。返回点击回执。
   *
   * <p>
   * 注意参数类型必须是 Long:控制器传的就是 Long,如果这里再放一个 long 重载,重载解析会
   * 选中参数类型完全匹配的那个,另一个就成了永远不生效的死代码(改接口行为时尤其容易踩)。
   */
  public RespBodyVo clickElementBySelector(Long browserId, String selector) {
    return clickElementBySelector(browserId, selector, null, null);
  }

  /**
   * 按选择器点击
   *
   * @param mode      {@code auto}(默认:原生失败自动降级为 JS 派发)/{@code native}/{@code js}
   * @param timeoutMs 按次覆盖超时(毫秒)
   */
  public RespBodyVo clickElementBySelector(Long browserId, String selector, String mode, Integer timeoutMs) {
    return clickElementBySelector(browserId, selector, mode, timeoutMs, null);
  }

  /**
   * 按选择器点击
   *
   * @param mode      {@code auto}(默认:原生失败自动降级为 JS 派发)/{@code native}/{@code js}
   * @param timeoutMs 按次覆盖超时(毫秒)
   * @param frame     frame 序号(见 {@code list_frames},0 是主 frame)或 URL/name 子串;不传就是主 frame。
   *                  目标在跨域 iframe 里时必传 —— {@code page.locator} 够不着 iframe 内部
   */
  public RespBodyVo clickElementBySelector(Long browserId, String selector, String mode, Integer timeoutMs,
      String frame) {
    return clickElementBySelector(browserId, selector, mode, timeoutMs, frame, null);
  }

  /**
   * 按选择器点击
   *
   * @param mode      {@code auto}(默认:原生失败自动降级为 JS 派发)/{@code native}/{@code js}
   * @param timeoutMs 按次覆盖超时(毫秒)
   * @param frame     frame 序号(见 {@code list_frames},0 是主 frame)或 URL/name 子串;不传就是主 frame。
   *                  目标在跨域 iframe 里时必传 —— {@code page.locator} 够不着 iframe 内部
   * @param nth       选择器命中多个时,显式指定要第几个(0 基);不传则按「优先可接收事件的可见元素」挑
   */
  public RespBodyVo clickElementBySelector(Long browserId, String selector, String mode, Integer timeoutMs,
      String frame, Integer nth) {
    return withInstance(browserId, inst -> {
      ActionTarget resolved;
      Frame probeFrame;
      try {
        probeFrame = frame == null || frame.isBlank() ? null : frameOf(inst, frame);
        resolved = resolveActionTarget(frameOf(inst, frame), selector, "click_element_by_selector", nth);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("click_element_by_selector 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        // 匹配 0 个 / 全都不可见:当场说清,不等到可操作性超时(那时报的是 ACTION_TIMEOUT,方向全错)
        return RespBodyVo.fail(locateFailure("click_element_by_selector",
            "选择器 " + selector + frameSuffix(frame), e));
      }
      Locator target = resolved.locator;
      Kv before = stateProbe(inst, probeFrame);
      ActionOutcome outcome = new ActionOutcome();
      outcome.extra.set(resolved.describe());
      try {
        Locator locator = target;
        clickWithMode(locator, mode, outcome, () -> nativeClick(locator,timeoutMs));
      } catch (PlaywrightException e) {
        return actionErrorOrEffect("click_element_by_selector", before, inst, probeFrame, e,
            locateFailure("click_element_by_selector", "选择器 " + selector + frameSuffix(frame), e)
                + resolved.failureSuffix());
      }
      return okWithReceipt(before, inst, "click_element_by_selector", outcome.extra, probeFrame);
    });
  }

  public RespBodyVo inputTextBySelector(Long browserId, String selector, String value) {
    return inputTextBySelector(browserId, selector, value, null);
  }

  public RespBodyVo inputTextBySelector(Long browserId, String selector, String value, String mode) {
    return inputTextBySelector(browserId, selector, value, mode, null);
  }

  /** 同上,{@code frame} 非空时把选择器限定在指定 frame 里(见 {@code click_element_by_selector} 的说明) */
  public RespBodyVo inputTextBySelector(Long browserId, String selector, String value, String mode, String frame) {
    return inputTextBySelector(browserId, selector, value, mode, frame, null);
  }

  /** 同上,{@code nth} 用于「选择器命中多个、我就要第 N 个」(0 基) */
  public RespBodyVo inputTextBySelector(Long browserId, String selector, String value, String mode, String frame,
      Integer nth) {
    return withInstance(browserId, inst -> {
      ActionOutcome outcome = new ActionOutcome();
      ActionTarget resolved;
      try {
        resolved = resolveActionTarget(frameOf(inst, frame), selector, "input_text_by_selector", nth);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("input_text_by_selector 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(locateFailure("input_text_by_selector",
            "选择器 " + selector + frameSuffix(frame), e));
      }
      outcome.extra.set(resolved.describe());
      try {
        fillWithMode(resolved.locator, value, mode, outcome);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(locateFailure("input_text_by_selector",
            "选择器 " + selector + frameSuffix(frame), e) + resolved.failureSuffix());
      }
      return inputResult(outcome);
    });
  }

  /** 报错信息里带上 frame,免得「选择器明明对」却查不出是找错了文档 */
  private static String frameSuffix(String frame) {
    return frame == null || frame.isBlank() ? "" : "（frame=" + frame + "）";
  }

  /**
   * 按可见文本点击
   *
   * <p>
   * 直接点 `getByText` 命中的那个节点是靠不住的:实测政务站点的悬浮菜单里,文本命中的是 `<div class="scrollList">`
   * 这类纯文本容器,接口返回成功但什么也没发生。所以这里先向上找
   * **最近的可点击祖先**(`a`/`button`/`[role=button]`/`[onclick]`),找到就点它,找不到才退回
   * 点文本节点本身;返回的 data 里带上真正点中的 `tag` 与 `outerHtml`,假成功一眼可见。
   */
  public RespBodyVo clickElementByText(Long browserId, String text) {
    return clickElementByText(browserId, text, null);
  }

  public RespBodyVo clickElementByText(Long browserId, String text, String mode) {
    return clickElementByText(browserId, text, mode, null, null);
  }

  /** Same as above; {@code exact} requires the whole text to match instead of a substring. */
  public RespBodyVo clickElementByText(Long browserId, String text, String mode, Boolean exact, Integer timeoutMs) {
    return withInstance(browserId, inst -> {
      Kv before = stateProbe(inst);
      TextHit hit = resolveByText(inst, text, Boolean.TRUE.equals(exact));
      if (hit == null) {
        return RespBodyVo.fail("click_element_by_text 失败：没找到文本为「" + text + "」的元素");
      }
      try {
        Kv info = describe(hit.locator, hit.marker);
        info.set(hit.describeMatch());
        ActionOutcome outcome = new ActionOutcome();
        try {
          clickWithMode(hit.locator, mode, outcome, () -> nativeClick(hit.locator,timeoutMs));
        } catch (PlaywrightException e) {
          return actionErrorOrEffect("click_element_by_text", before, inst, null, e,
              locateFailure("click_element_by_text", "文本 " + text, e));
        }
        info.set(outcome.extra);
        return okWithHit(before, inst, "click_element_by_text", info);
      } finally {
        // 定位用的临时属性必须等动作做完再摘:定位器是惰性求值的,提前摘掉就选不中元素了
        hit.cleanup();
      }
    });
  }

  /** 文本命中的元素与它的临时标记属性 */
  private static final class TextHit {
    final Locator locator;
    final String marker;
    /** exact=与查询完全相同,contains=只是包含(见 {@link #resolveByText} 的打分) */
    final String how;
    /** 命中元素的文本长度:contains 命中时这是判断「是不是点错了」的第一线索 */
    final int textLength;
    /** 这次查询一共有几个候选 */
    final int candidates;
    /** 命中元素本身(或它最近的可点击祖先)是不是可点击的 */
    final boolean clickable;

    TextHit(Locator locator, String marker) {
      this(locator, marker, null, -1, -1, false);
    }

    TextHit(Locator locator, String marker, String how, int textLength, int candidates, boolean clickable) {
      this.locator = locator;
      this.marker = marker;
      this.how = how;
      this.textLength = textLength;
      this.candidates = candidates;
      this.clickable = clickable;
    }

    /** 把「这次到底是怎么匹配上的」写进回执,点错元素时一眼可见 */
    Kv describeMatch() {
      Kv kv = new Kv();
      if (how != null) {
        kv.set("textMatch", how).set("textLength", textLength).set("textCandidates", candidates)
            .set("textClickable", clickable);
        if (!clickable) {
          kv.set("textMatchNote", "命中元素本身不是可点击元素,也没有可点击祖先(a/button/[role=button]):"
              + "点它很可能什么都不发生,请改用 click_element_by_selector 或按索引点");
        } else if (!"exact".equals(how)) {
          kv.set("textMatchNote", "这次是**包含**匹配(不是完全相等),命中元素文本长 " + textLength
              + " 字符;若这不是你想点的那个,说明短文本被更长的容器抢先匹配了,"
              + "请改用 click_element_by_selector 或先 get_browser_state 按索引点");
        }
      }
      return kv;
    }

    void cleanup() {
      if (marker == null) {
        return;
      }
      try {
        // The click may have navigated away: evaluate() would wait 30 s for the gone element, evaluateAll() does not.
        locator.evaluateAll("(list, m) => list.forEach(e => e.removeAttribute(m))", marker);
      } catch (PlaywrightException e) {
        log.debug("清理临时标记失败:{}", briefMessage(e.getMessage()));
      }
    }
  }

  /**
   * 文本定位:优先返回"最近的可点击祖先"
   *
   * <p>
   * 给命中的元素打一个临时属性,再用属性选择器取回,这样拿到的定位器只指向这一个元素, 不受祖先/兄弟节点同名文本的影响。属性由调用方在动作完成后清理(见
   * {@link TextHit#cleanup()})。
   *
   * <p>
   * <b>为什么要给候选打分</b>:{@code page.getByText} 传字符串时是**大小写不敏感的包含匹配**,
   * 而这里原来取的是**文档顺序里的第一个**候选。实测在 DeepSeek 平台的开票表单上,{@code text=Submit}
   * 命中的是「Invoice Rules」那段说明文字 —— 因为第 4 条写着 "cannot be changed once **submit**ted",
   * 于是点了一个两千多字符的纯文本容器:回执 {@code ok:true},页面毫无反应,真正的 Submit 按钮一动没动。
   * 现在按「完全相等 → 有可点击祖先 → 可见 → 文本短」的元组打分取最优,并把「这是包含命中」
   * 一并写进回执({@link TextHit#describeMatch()}),点错元素时一眼可见。
   */
  private TextHit resolveByText(BrowserInstance inst, String text) {
    return resolveByText(inst, text, false);
  }

  private TextHit resolveByText(BrowserInstance inst, String text, boolean exact) {
    Locator candidates = exact ? inst.page.getByText(text, new Page.GetByTextOptions().setExact(true))
        : inst.page.getByText(text);
    int count;
    try {
      count = candidates.count();
    } catch (PlaywrightException e) {
      return null;
    }
    if (count == 0) {
      // 文本候选为 0 时回退到图标语义匹配:纯图标按钮(如通话入口)innerText 为空,
      // 语义全在 aria-label/title 与 svg use href 上,「语音」「phone」这类查询应能命中
      return resolveByIcon(inst, text, exact);
    }
    String marker = "data-br-hit-" + System.nanoTime();
    try {
      JSONObject args = new JSONObject();
      args.put("marker", marker);
      args.put("query", text);
      Object picked = candidates.evaluateAll(TEXT_HIT_SCRIPT, args);
      if (picked instanceof Map) {
        Map<?, ?> info = (Map<?, ?>) picked;
        return new TextHit(inst.page.locator("[" + marker + "='1']").first(), marker,
            info.get("how") == null ? null : String.valueOf(info.get("how")), asInt(info.get("length")),
            asInt(info.get("candidates")), Boolean.TRUE.equals(info.get("clickable")));
      }
    } catch (PlaywrightException e) {
      log.debug("文本候选打分失败,退回第一个候选:{}", briefMessage(e.getMessage()));
    }
    return new TextHit(candidates.first(), null);
  }

  /**
   * 图标语义定位:文本候选为 0 时的回退(见 {@link #resolveByText})
   *
   * <p>
   * 纯图标按钮 innerText 为空,语义在 aria-label/title(含最近带 aria-label 的祖先)与 svg {@code <use>}
   * 的 href(如 {@code #phone-telephone})上。对全页元素按同样的「可点击祖先优先」原则打分取最优,
   * 复用同一套临时标记机制,命中方式写进回执({@code textMatch: icon}),调用方一眼可见这次不是按文本命中的。
   */
  private TextHit resolveByIcon(BrowserInstance inst, String text, boolean exact) {
    String marker = "data-br-hit-" + System.nanoTime();
    try {
      JSONObject args = new JSONObject();
      args.put("marker", marker);
      args.put("query", text);
      args.put("exact", exact);
      Object picked = inst.page.evaluate(ICON_HIT_SCRIPT, args);
      if (picked instanceof Map) {
        Map<?, ?> info = (Map<?, ?>) picked;
        return new TextHit(inst.page.locator("[" + marker + "='1']").first(), marker,
            info.get("how") == null ? null : String.valueOf(info.get("how")), asInt(info.get("length")),
            asInt(info.get("candidates")), Boolean.TRUE.equals(info.get("clickable")));
      }
    } catch (PlaywrightException e) {
      log.debug("图标语义匹配失败:{}", briefMessage(e.getMessage()));
    }
    return null;
  }

  /**
   * 图标语义候选的打分脚本
   *
   * <p>
   * 候选语义 = aria-label(title) + svg use 的 href。打分元组与文本版一致:
   * {@code [是否完全相等, 是否有可点击祖先, 是否可见, 语义长度]},按字典序取最小。
   * how 返回 {@code icon:exact / icon:contains},与文本命中的 exact/contains 区分开。
   */
  private static final String ICON_HIT_SCRIPT = """
      (args) => {
        const norm = (s) => String(s == null ? '' : s).replace(/\\s+/g, ' ').trim().toLowerCase();
        const nq = norm(args.query);
        const clickableSel = 'a,button,[role=button],input[type=button],input[type=submit],[onclick]';
        let best = null, bestScore = null, bestHow = null, bestClickable = false, candidates = 0;
        const all = document.querySelectorAll('*');
        for (const e of all) {
          if (!e.querySelector || !(e.querySelector('use') || e.getAttribute('aria-label') || e.getAttribute('title'))) continue;
          let label = e.getAttribute('aria-label') || e.getAttribute('title') || '';
          if (!label) {
            const labeled = e.closest('[aria-label]');
            if (labeled) label = labeled.getAttribute('aria-label') || '';
          }
          let href = '';
          const use = e.querySelector('use');
          if (use) href = use.getAttribute('href') || use.getAttribute('xlink:href') || '';
          const semantic = norm(label + ' ' + href);
          if (!semantic) continue;
          candidates++;
          const hit = semantic === nq ? 'icon:exact' : (!args.exact && semantic.includes(nq) ? 'icon:contains' : null);
          if (!hit) continue;
          const anc = e.closest(clickableSel);
          const target = anc || e;
          let visible = true;
          try {
            const r = target.getBoundingClientRect();
            const st = window.getComputedStyle(target);
            visible = r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none';
          } catch (err) { /* 量不到几何就按可见处理 */ }
          const score = [hit === 'icon:exact' ? 0 : 1, anc ? 0 : 1, visible ? 0 : 1, semantic.length];
          if (!bestScore || score < bestScore) {
            bestScore = score;
            best = target;
            bestHow = hit;
            bestClickable = !!anc;
          }
        }
        if (!best) return null;
        best.setAttribute(args.marker, '1');
        return {tag: best.tagName, how: bestHow, length: bestScore[3], candidates: candidates,
                clickable: bestClickable};
      }
      """;

  /**
   * 文本候选的打分脚本
   *
   * <p>
   * 打分元组 {@code [是否完全相等, 是否有可点击祖先, 是否可见, 文本长度]},按字典序取最小。
   * 把「文本长度」放在最后是兜底:即使两条都不完全相等,也该点那个短的(按钮上的标签),
   * 而不是把整段正文都算进去的长容器。{@code closest} 命中自身,所以 {@code <div role="button">Submit</div>}
   * 这类目标自己就算可点击。
   */
  private static final String TEXT_HIT_SCRIPT = """
      (els, args) => {
        const cmp = (a, b) => {
          for (let i = 0; i < a.length; i++) { if (a[i] !== b[i]) return a[i] - b[i]; }
          return 0;
        };
        const norm = (s) => String(s == null ? '' : s).replace(/\\s+/g, ' ').trim().toLowerCase();
        const nq = norm(args.query);
        const clickableSel = 'a,button,[role=button],input[type=button],input[type=submit],[onclick]';
        let best = null, bestScore = null, bestHow = null, bestClickable = false;
        for (const e of els) {
          let t;
          try { t = norm(e.innerText || e.textContent); } catch (err) { continue; }
          const anc = e.closest(clickableSel);
          const target = anc || e;
          let visible = true;
          try {
            const r = target.getBoundingClientRect();
            const st = window.getComputedStyle(target);
            visible = r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none';
          } catch (err) { /* 量不到几何就按可见处理,别因为取不到就把唯一候选排到最后 */ }
          const score = [t === nq ? 0 : 1, anc ? 0 : 1, visible ? 0 : 1, t.length];
          if (!bestScore || cmp(score, bestScore) < 0) {
            bestScore = score;
            best = target;
            bestHow = t === nq ? 'exact' : 'contains';
            bestClickable = !!anc;
          }
        }
        if (!best) return null;
        best.setAttribute(args.marker, '1');
        return {tag: best.tagName, how: bestHow, length: bestScore[3], candidates: els.length,
                clickable: bestClickable};
      }
      """;

  /** 命中元素的可读描述:tag、文本、outerHtml 片段,用来判断到底点中了什么 */
  private static Kv describe(Locator locator) {
    return describe(locator, null);
  }

  /** marker 非空时从 outerHtml 里摘掉定位用的临时属性,免得把实现细节报给调用方 */
  private static Kv describe(Locator locator, String marker) {
    Kv info = Kv.by("tag", null).set("text", null).set("outerHtml", null);
    try {
      info.set("tag", locator.evaluate("e => e.tagName"));
      info.set("text", truncate(String.valueOf(locator.evaluate("e => (e.innerText || '').trim()")), 200));
      String html = String.valueOf(locator.evaluate("e => e.outerHTML"));
      if (marker != null) {
        html = html.replaceAll("\\s*" + Pattern.quote(marker) + "=\"1\"", "");
      }
      info.set("outerHtml", truncate(html, 300));
    } catch (PlaywrightException e) {
      log.debug("读取命中元素信息失败:{}", briefMessage(e.getMessage()));
    }
    return info;
  }

  /** 带回执与命中信息的成功响应 */
  private static RespBodyVo okWithHit(Kv before, BrowserInstance inst, String action, Kv hit) {
    return okWithReceipt(before, inst, action, hit);
  }

  public RespBodyVo clickElementByRole(Long browserId, String role, String name) {
    return clickElementByRole(browserId, role, name, null);
  }

  public RespBodyVo clickElementByRole(Long browserId, String role, String name, String mode) {
    return clickElementByRole(browserId, role, name, mode, null, null, null, null, null);
  }

  public RespBodyVo clickElementByRole(Long browserId, String role, String name, String mode,
      String scope, String frame, Integer nth, Boolean exact, Integer timeoutMs) {
    return withInstance(browserId, inst -> {
      CommandControl.checkpoint("locating");
      Frame root = frameOf(inst, frame);
      Locator matches = root.locator(scope == null || scope.isBlank() ? "body" : scope)
          .getByRole(AriaRole.valueOf(role.toUpperCase(Locale.ROOT)),
              new Locator.GetByRoleOptions().setName(name).setExact(Boolean.TRUE.equals(exact)));
      int count = matches.count();
      if (count == 0 || (count > 1 && nth == null) || (nth != null && (nth < 0 || nth >= count))) {
        List<Kv> candidates = new ArrayList<>();
        for (int i = 0; i < Math.min(5, count); i++) {
          candidates.add(describe(matches.nth(i)).set("index", i));
        }
        RespBodyVo failure = RespBodyVo.fail(count > 1 ? "[AMBIGUOUS_LOCATOR] Narrow scope or supply nth" : "[ELEMENT_NOT_FOUND] No matching role");
        failure.setData(Kv.by("matched", count).set("candidates", candidates).set("actionExecuted", false));
        return failure;
      }
      int chosen = nth == null ? 0 : nth;
      Locator locator = matches.nth(chosen);
      Kv info = describe(locator).set("matched", count).set("chosenIndex", chosen).set("scope", scope);
      Kv before = stateProbe(inst);
      ActionOutcome outcome = new ActionOutcome();
      try {
        clickWithMode(locator, mode, outcome, () -> nativeClick(locator,timeoutMs));
      } catch (PlaywrightException e) {
        return actionErrorOrEffect("click_element_by_role", before, inst, null, e,
            locateFailure("click_element_by_role", "role " + role, e));
      }
      info.set(outcome.extra);
      return okWithHit(before, inst, "click_element_by_role", info);
    });
  }

  public RespBodyVo inputTextByLabel(Long browserId, String label, String value) {
    return inputTextByLabel(browserId, label, value, null);
  }

  public RespBodyVo inputTextByLabel(Long browserId, String label, String value, String mode) {
    return withInstance(browserId, inst -> {
      ActionOutcome outcome = new ActionOutcome();
      try {
        fillWithMode(inst.page.getByLabel(label).first(), value, mode, outcome);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(locateFailure("input_text_by_label", "标签 " + label, e));
      }
      return inputResult(outcome);
    });
  }

  /**
   * 悬停后立刻点击同一个元素
   *
   * <p>
   * 悬浮菜单必须 hover 才渲染,而 hover_element_by_index → click_element_by_index 两步走,
   * 中间隔着一次推理往返,菜单早收起来了(实测政务站点的「我要查询」下拉菜单)。这里把两步合成 一次调用,中间只留一个可调的 hoverDelayMs(默认
   * 300 毫秒)。
   */
  public RespBodyVo hoverAndClick(Long browserId, Integer index, String selector, Integer hoverDelayMs) {
    return hoverAndClick(browserId, index, selector, hoverDelayMs, null);
  }

  public RespBodyVo hoverAndClick(Long browserId, Integer index, String selector, Integer hoverDelayMs, String mode) {
    return withInstance(browserId, inst -> {
      Locator locator;
      String target;
      if (index != null) {
        locator = locatorOf(inst, index);
        target = "index=" + index;
        if (locator == null) {
          return RespBodyVo.fail("hover_and_click 索引越界: " + index + indexHint(inst));
        }
      } else if (selector != null && !selector.isEmpty()) {
        locator = inst.page.locator(selector).first();
        target = "选择器 " + selector;
      } else {
        return RespBodyVo.fail("hover_and_click 需要 index 或 selector");
      }
      Kv before = stateProbe(inst);
      Kv info = describe(locator);
      ActionOutcome outcome = new ActionOutcome();
      try {
        locator.hover(new Locator.HoverOptions().setTimeout(actionTimeoutMs()));
        sleepQuietly(hoverDelayMs == null ? 300 : hoverDelayMs);
        clickWithMode(locator, mode, outcome, () -> nativeClick(locator,null));
      } catch (PlaywrightException e) {
        return actionErrorOrEffect("hover_and_click", before, inst, null, e,
            locateFailure("hover_and_click", target, e));
      }
      info.set(outcome.extra);
      return okWithHit(before, inst, "hover_and_click", info);
    });
  }

  /**
   * 清空输入框,返回 data.value(清空后的值)
   *
   * <p>
   * `input_text` 的 text 是必填参数,传空串会被参数校验挡掉(HTTP 500「缺少参数 text」),
   * 所以清空要单独走这个接口。index 与 selector 传一个即可。
   */
  public RespBodyVo clearText(Long browserId, Integer index, String selector) {
    return withInstance(browserId, inst -> {
      Locator locator;
      String target;
      if (index != null) {
        locator = locatorOf(inst, index);
        target = "index=" + index;
        if (locator == null) {
          return RespBodyVo.fail("clear_text 索引越界: " + index + indexHint(inst));
        }
      } else if (selector != null && !selector.isEmpty()) {
        locator = inst.page.locator(selector).first();
        target = "选择器 " + selector;
      } else {
        return RespBodyVo.fail("clear_text 需要 index 或 selector");
      }
      Kv data = Kv.by("value", null);
      try {
        fillEditable(locator, "");
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(locateFailure("clear_text", target, e));
      }
      try {
        // An input handler can remove the field. Like inputValue(), follow an associated label.
        data.set("value", locator.evaluateAll("([el]) => (el?.control || el)?.value ?? null"));
      } catch (PlaywrightException e) {
        log.debug("clear_text 读回值失败:{}", briefMessage(e.getMessage()));
      }
      return RespBodyVo.ok(data);
    });
  }

  // ==================== 标签页 ====================

  public RespBodyVo getTabs(Long browserId) {
    return withInstance(browserId, inst -> {
      pumpEvents(inst);
      return RespBodyVo.ok(Kv.by("tabs", tabs(inst)).set("lastPopupAt", inst.lastPopupAt));
    });
  }

  /** 开一个归这个任务所有的页签并带到最前:有头窗口被遮住时会丢掉真实鼠标输入。不改当前页。 */
  Page openPage(BrowserInstance inst) {
    Page page = inst.context.newPage();
    claimPage(inst, page);
    activate(page);
    return page;
  }

  public RespBodyVo newTab(Long browserId, String url) {
    return withInstance(browserId, inst -> {
      Page page = openPage(inst);
      if (url != null && !url.isEmpty()) {
        page.navigate(url);
      }
      inst.page = page;
      // 新建页签后同样带到最前,便于人工观察
      activate(page);
      List<Page> pages = pagesOf(inst);
      return RespBodyVo.ok(Kv.by("pageIndex", pages.indexOf(page)).set("url", page.url()));
    });
  }

  // ==================== 等待 ====================

  public RespBodyVo waitForElement(Long browserId, String selector, Double timeoutSeconds) {
    return waitForElement(browserId, selector, timeoutSeconds, null);
  }

  /** 同上,{@code frame} 非空时只等指定 frame 里的元素 */
  public RespBodyVo waitForElement(Long browserId, String selector, Double timeoutSeconds, String frame) {
    return withInstance(browserId, inst -> {
      Locator target;
      try {
        target = locatorIn(inst, frame, selector);
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("wait_for_element 失败：" + e.getMessage());
      }
      try {
        target.waitFor(new Locator.WaitForOptions().setTimeout(timeoutMillis(timeoutSeconds)));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(waitFailure("wait_for_element", e));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo waitForText(Long browserId, String text, Double timeoutSeconds) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.getByText(text).first().waitFor(new Locator.WaitForOptions().setTimeout(timeoutMillis(timeoutSeconds)));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(waitFailure("wait_for_text", e));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo waitForUrl(Long browserId, String url, Double timeoutSeconds) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.waitForURL(url, new Page.WaitForURLOptions().setTimeout(timeoutMillis(timeoutSeconds)));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(waitFailure("wait_for_url", e));
      }
      return RespBodyVo.ok(Kv.by("url", inst.page.url()));
    });
  }

  public RespBodyVo waitForLoad(Long browserId, String state, Double timeoutSeconds) {
    return withInstance(browserId, inst -> {
      LoadState loadState = "networkidle".equalsIgnoreCase(state) ? LoadState.NETWORKIDLE
          : "domcontentloaded".equalsIgnoreCase(state) ? LoadState.DOMCONTENTLOADED : LoadState.LOAD;
      try {
        inst.page.waitForLoadState(loadState,
            new Page.WaitForLoadStateOptions().setTimeout(timeoutMillis(timeoutSeconds)));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(waitFailure("wait_for_load", e));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo waitForFunction(Long browserId, String expression, Double timeoutSeconds) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.waitForFunction(expression, null,
            new Page.WaitForFunctionOptions().setTimeout(timeoutMillis(timeoutSeconds)));
      } catch (PlaywrightException e) {
        if (!blockedByCsp(e)) {
          return RespBodyVo.fail(waitFailure("wait_for_function", e));
        }
        return pollFunction(inst, expression, (long) timeoutMillis(timeoutSeconds));
      }
      return RespBodyVo.ok();
    });
  }

  /** Playwright's waitForFunction needs eval inside the page, which strict sites forbid; evaluate does not. */
  private static boolean blockedByCsp(PlaywrightException e) {
    String message = String.valueOf(e.getMessage());
    return message.contains("unsafe-eval") || message.contains("Content Security Policy") || message.contains("EvalError");
  }

  private static RespBodyVo pollFunction(BrowserInstance inst, String expression, long timeoutMs) {
    long startedAt = System.currentTimeMillis();
    long deadline = startedAt + timeoutMs;
    String lastError = null;
    while (System.currentTimeMillis() < deadline) {
      try {
        if (truthyJs(inst.page.evaluate(expression))) {
          return RespBodyVo.ok(Kv.by("fallback", "evaluate-poll").set("waitedMs", System.currentTimeMillis() - startedAt));
        }
        lastError = null;
      } catch (PlaywrightException e) {
        // Navigation destroys the execution context, so an error here usually means "try again".
        lastError = briefMessage(e.getMessage());
      }
      pumpEvents(inst);
    }
    RespBodyVo failure = RespBodyVo.fail("wait_for_function 失败：" + timeoutMs + " 毫秒内表达式没有变为真"
        + (lastError == null ? "" : "（最后一次报错：" + lastError + "）"));
    failure.setData(Kv.by("errorCode", "ACTION_TIMEOUT").set("fallback", "evaluate-poll"));
    return failure;
  }

  private static boolean truthyJs(Object value) {
    if (value == null || Boolean.FALSE.equals(value)) {
      return false;
    }
    if (value instanceof Number number) {
      return number.doubleValue() != 0 && !Double.isNaN(number.doubleValue());
    }
    return !(value instanceof String text) || !text.isEmpty();
  }

  /** 页面「安静下来」的判据:DOM 变更计数与在途请求数都不再变化 */
  private static final String MUTATION_PROBE = """
      () => {
        if (!window.__brIdle) {
          window.__brIdle = {mutations: 0, since: Date.now()};
          try {
            new MutationObserver((records) => {
              window.__brIdle.mutations += records.length;
              window.__brIdle.since = Date.now();
            }).observe(document.documentElement || document, {
              childList: true, subtree: true, attributes: true, characterData: true
            });
          } catch (e) {
            window.__brIdle.error = String(e);
          }
        }
        return {mutations: window.__brIdle.mutations, since: window.__brIdle.since,
                error: window.__brIdle.error || null};
      }
      """;

  /**
   * 等页面安静下来:DOM 不再变动 + 没有在途请求
   *
   * <p>
   * <b>为什么需要它</b>:分步表单/SPA 上「点一下 → 等它自己保存/渲染完」是最常见的节奏,而固定
   * {@code wait} 要么等不够(点击被吞、读到旧状态)要么等太久(每次白等几秒,几十步下来就是几分钟)。
   * 这里给一个与站点无关的判据:连续 {@code quietMs} 毫秒内既没有 DOM 变更、也没有在途请求,就算安静。
   *
   * <p>
   * 与 {@code wait_for_function} 的区别:那个要你自己写条件;这个不需要知道站点内部在干什么。
   *
   * @param quietMs   需要连续安静多久(毫秒),默认 500
   * @param selector  额外条件:这个选择器出现才算数(可选)
   * @param text      额外条件:页面上出现这段文本才算数(可选)
   * @return {@code {idle:true, waitedMs, mutations, inflight, quietMs}};超时返回失败并带上当时的计数,
   *         便于判断是「网络一直没停」还是「DOM 一直在变」
   */
  public RespBodyVo waitForIdle(Long browserId, Integer quietMs, Double timeoutSeconds, String selector, String text) {
    return withInstance(browserId, inst -> {
      long quiet = quietMs == null || quietMs < 0 ? 500 : quietMs;
      long timeout = (long) timeoutMillis(timeoutSeconds);
      long startedAt = System.currentTimeMillis();
      long deadline = startedAt + timeout;
      int mutations = -1;
      long stableSince = startedAt;
      int inflight = 0;
      // 网络记录默认按需:不在这里挂上就永远读不到在途请求数,而「inflight==0」是本方法的核心判据 ——
      // 那会让 wait_for_idle 在任何页面上都立刻「安静了」,比不判更糟。配置成 off 时如实降级:
      // 只看 DOM 变更,并在回执里说明「这次没有网络维度」。
      boolean networkTracked = ensureRequestRecorder(inst);
      // 轮询间隔按拍退避:100 → 250 → 500ms 封顶。
      //
      // 原来固定 100ms:timeoutSeconds:300 的等待就是 3000 轮、每轮至少一次 CDP 往返
      // (带 selector/text 时是 3 次),而它要等的事(网络停下、动画结束)通常以秒计 ——
      // 前几拍密一点是为了抓「瞬间就完成」的页面,之后再摊开并不影响正确性:
      // 只要两次相邻观测之间没有漏掉整段 quietMs,判据就不会误判。
      long poll = 100;
      int tick = 0;
      while (true) {
        long now = System.currentTimeMillis();
        int current = readMutationCount(inst);
        inflight = networkTracked ? inst.inflight.get() : 0;
        boolean extra = (selector == null || selector.isBlank() || countOf(inst, selector) > 0)
            && (text == null || text.isBlank() || bodyContains(inst, text));
        if (current != mutations) {
          mutations = current;
          stableSince = now;
        }
        if (extra && inflight == 0 && now - stableSince >= quiet) {
          Kv idle = Kv.by("idle", true).set("waitedMs", now - startedAt).set("mutations", mutations)
              .set("inflight", 0).set("quietMs", quiet).set("timeoutSeconds", timeout / 1000.0)
              .set("url", safeUrl(inst.page)).set("networkTracked", networkTracked);
          if (!networkTracked) {
            idle.set(networkRecordingOffNote());
          }
          return RespBodyVo.ok(idle);
        }
        if (now >= deadline) {
          Kv data = Kv.by("idle", false).set("waitedMs", now - startedAt).set("mutations", mutations)
              .set("inflight", inflight).set("quietMs", quiet).set("url", safeUrl(inst.page))
              .set("networkTracked", networkTracked)
              .set("selectorMatched", selector == null || selector.isBlank() || countOf(inst, selector) > 0)
              .set("textMatched", text == null || text.isBlank() || bodyContains(inst, text));
          RespBodyVo failure = RespBodyVo.fail("wait_for_idle 失败：" + (timeout / 1000.0) + " 秒内页面没有安静下来"
              + (networkTracked ? "（在途请求 " + inflight + " 个" : "（网络维度未启用")
              + "，DOM 变更累计 " + mutations + " 次）");
          failure.setData(data);
          return failure;
        }
        inst.page.waitForTimeout(poll);
        tick++;
        poll = tick <= 2 ? 100 : (tick <= 6 ? 250 : 500);
      }
    });
  }

  /** 读页面里的 DOM 变更计数(第一次调用会装上 MutationObserver) */
  private static int readMutationCount(BrowserInstance inst) {
    try {
      Object result = inst.page.evaluate(MUTATION_PROBE);
      if (result instanceof Map) {
        Object mutations = ((Map<?, ?>) result).get("mutations");
        return mutations instanceof Number ? ((Number) mutations).intValue() : 0;
      }
    } catch (PlaywrightException e) {
      log.debug("读取 DOM 变更计数失败:{}", briefMessage(e.getMessage()));
    }
    return 0;
  }

  private static int countOf(BrowserInstance inst, String selector) {
    try {
      return inst.page.locator(selector).count();
    } catch (PlaywrightException e) {
      return 0;
    }
  }

  private static boolean bodyContains(BrowserInstance inst, String text) {
    try {
      return Boolean.TRUE.equals(inst.page.evaluate(
          "(t) => (document.body ? document.body.innerText : '').includes(t)", text));
    } catch (PlaywrightException e) {
      return false;
    }
  }

  // ==================== 等内容稳定 / 等数量达标 ====================

  /** 内容指纹:正文 + 控件值 + 表格单元文本。与「DOM 变更计数」不同,它只看内容有没有变 */
  private static final String CONTENT_FINGERPRINT = """
      (scope) => {
        const root = scope ? document.querySelector(scope) : document.body;
        if (!root) return null;
        const parts = [root.innerText || ''];
        root.querySelectorAll('input,textarea,select').forEach(e => parts.push(String(e.value), String(e.checked)));
        root.querySelectorAll('table tr').forEach(r => parts.push((r.innerText || '').replace(/\\s+/g, ' ')));
        const source = parts.join('|');
        let hash = 2166136261;
        for (let i = 0; i < source.length; i++) hash = Math.imul(hash ^ source.charCodeAt(i), 16777619);
        const content = scope ? root : (document.querySelector('main,[role="main"]') || root);
        const visible = (e) => {
          const box = e.getBoundingClientRect();
          if (box.width <= 0 || box.height <= 0) return false;
          const style = getComputedStyle(e);
          return style.visibility !== 'hidden' && style.display !== 'none' && style.opacity !== '0';
        };
        const hasContent = (content.innerText || '').trim().length > 0
            || !!content.querySelector('input,textarea,select,img,canvas,svg,video,iframe');
        const loading = [...root.querySelectorAll(
            '[aria-busy="true"],[role="progressbar"],[class*="spinner" i],[class*="loading" i],[class*="skeleton" i]')]
            .slice(0, 50).some(visible);
        return {
          length: source.length,
          hasContent,
          loading,
          fingerprint: String(hash >>> 0),
          // 稳定之后调用方多半就是要读这段内容:顺手带回去,省掉一次 get_element_text / execute_js
          text: (root.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 2000)
        };
      }
      """;

  /**
   * 等内容稳定:正文/表单值/表格内容在连续 quietMs 毫秒内不再变化
   *
   * <p>
   * 与 {@code wait_for_idle} 的分工:idle 看的是「DOM 变更计数 + 在途请求」,适合「点一下、
   * 等它保存完」;stable 看的是**内容**,适合「搜索/查询结果异步刷新」——这时页面可能一直在动
   * (动画、计时器),但真正要读的内容会在某一刻定下来。
   *
   * <p>
   * 实测踩过的坑:点「查询」后立刻读结果,读到的是**上一次**的搜索结果,表现成「明明有这一行却
   * 找不到」。先 stable 再读就不会错位。
   *
   * @param selector 只盯这个容器(可选,默认整个 body)
   * @param quietMs  需要连续稳定多久,默认 800
   * @return {@code {stable:true, waitedMs, changes, length, fingerprint, text}};超时返回失败并带上
   *         「已变化几次 / 距上次变化多久」,便于判断是内容一直在刷还是压根没加载
   */
  public RespBodyVo waitForStable(Long browserId, String selector, Integer quietMs, Double timeoutSeconds) {
    return waitForStable(browserId, selector, quietMs, timeoutSeconds, false, null);
  }

  /**
   * Same as above, but an empty page or a visible spinner is not mistaken for "done".
   *
   * <p>A single-page app often sits unchanged and blank before it renders, which looks perfectly stable. Such a page
   * gets up to contentGraceMs more. It then reports contentReady:false, or fails when requireContent is set, because a
   * page can legitimately be empty and waiting forever would be worse.
   */
  public RespBodyVo waitForStable(Long browserId, String selector, Integer quietMs, Double timeoutSeconds,
      boolean requireContent, Integer contentGraceMs) {
    return withInstance(browserId, inst -> {
      long quiet = quietMs == null || quietMs < 0 ? 800 : quietMs;
      long timeout = (long) timeoutMillis(timeoutSeconds);
      long grace = contentGraceMs == null || contentGraceMs < 0 ? 5000 : contentGraceMs;
      long startedAt = System.currentTimeMillis();
      long deadline = startedAt + timeout;
      String last = null;
      long stableSince = startedAt;
      int changes = 0;
      int length = 0;
      while (true) {
        long now = System.currentTimeMillis();
        Kv probe = contentProbe(inst, selector);
        if (probe == null) {
          RespBodyVo failure = RespBodyVo.fail("wait_for_stable 失败：读不到内容指纹"
              + (selector == null || selector.isBlank() ? "" : "（选择器 " + selector + " 没有命中元素）"));
          failure.setData(Kv.by("stable", false).set("selector", selector).set("url", safeUrl(inst.page)));
          return failure;
        }
        String fingerprint = probe.getStr("fingerprint");
        length = asInt(probe.get("length"));
        if (!Objects.equals(fingerprint, last)) {
          last = fingerprint;
          stableSince = now;
          changes++;
        }
        boolean loading = Boolean.TRUE.equals(probe.get("loading"));
        boolean contentReady = Boolean.TRUE.equals(probe.get("hasContent")) && !loading;
        boolean quietEnough = now - stableSince >= quiet;
        boolean graceOver = now - stableSince >= quiet + grace || now >= deadline;
        if (quietEnough && (contentReady || graceOver)) {
          if (!contentReady && requireContent) {
            RespBodyVo failure = RespBodyVo.fail("[" + ActionError.CONTENT_NOT_READY + "] wait_for_stable 失败：页面不再变化，但"
                + (loading ? "仍显示加载指示器" : "主内容区是空的"));
            failure.setData(Kv.by("errorCode", ActionError.CONTENT_NOT_READY).set("stable", true).set("contentReady", false)
                .set("loading", loading).set("waitedMs", now - startedAt).set("url", safeUrl(inst.page))
                .set("hint", "用 get_page_diagnostics 查失败的请求与控制台错误。"));
            return failure;
          }
          Kv data = Kv.by("stable", true).set("contentReady", contentReady).set("loading", loading)
              .set("waitedMs", now - startedAt).set("quietMs", quiet)
              .set("changes", changes).set("length", length).set("fingerprint", fingerprint)
              .set("text", probe.get("text")).set("selector", selector).set("url", safeUrl(inst.page));
          if (!contentReady) {
            data.set("warning", (loading ? "页面不再变化，但仍显示加载指示器" : "页面不再变化，但主内容区是空的")
                + "：内容可能还没渲染或加载失败，用 get_page_diagnostics 排查。");
          }
          return RespBodyVo.ok(data);
        }
        if (now >= deadline) {
          RespBodyVo failure = RespBodyVo.fail("wait_for_stable 失败：" + (timeout / 1000.0)
              + " 秒内内容一直没稳定下来（已变化 " + changes + " 次，最近一次变化在 " + (now - stableSince) + " ms 前）");
          failure.setData(Kv.by("stable", false).set("waitedMs", now - startedAt).set("changes", changes)
              .set("quietMs", quiet).set("msSinceLastChange", now - stableSince).set("url", safeUrl(inst.page)));
          return failure;
        }
        inst.page.waitForTimeout(150);
      }
    });
  }

  /** 读内容指纹;读不到(容器不存在/脚本报错)返回 null */
  private static Kv contentProbe(BrowserInstance inst, String selector) {
    try {
      Object raw = inst.page.evaluate(CONTENT_FINGERPRINT, selector == null || selector.isBlank() ? null : selector);
      if (!(raw instanceof Map)) {
        return null;
      }
      Kv probe = new Kv();
      probe.putAll((Map<?, ?>) raw);
      return probe;
    } catch (PlaywrightException e) {
      return null;
    }
  }

  /**
   * 等某个选择器的命中数量达到条件
   *
   * <p>
   * 两个最常用的用途:等弹窗/遮罩**全部消失**({@code max:0})、等结果行**出现**({@code min:1})。
   * 以前这两件事都只能手写 {@code execute_js} 轮询,每写一次就多一段容易写错的循环。
   *
   * @param min/max/equals 三个条件可以只给一个,也可以一起给(都要满足)
   * @return {@code {matched:true, count, waitedMs}};超时返回失败并带上当时的 count
   */
  public RespBodyVo waitForCount(Long browserId, String selector, Integer min, Integer max, Integer equals,
      Double timeoutSeconds) {
    return withInstance(browserId, inst -> {
      if (min == null && max == null && equals == null) {
        return RespBodyVo.fail("wait_for_count 需要 min / max / equals 里至少一个条件");
      }
      long timeout = (long) timeoutMillis(timeoutSeconds);
      long startedAt = System.currentTimeMillis();
      long deadline = startedAt + timeout;
      int count = 0;
      while (true) {
        count = countOf(inst, selector);
        if ((min == null || count >= min) && (max == null || count <= max) && (equals == null || count == equals)) {
          return RespBodyVo.ok(Kv.by("matched", true).set("count", count).set("waitedMs",
              System.currentTimeMillis() - startedAt).set("selector", selector).set("url", safeUrl(inst.page)));
        }
        long now = System.currentTimeMillis();
        if (now >= deadline) {
          RespBodyVo failure = RespBodyVo.fail("wait_for_count 失败：" + (timeout / 1000.0) + " 秒内 " + selector
              + " 的命中数没达到条件（实际 " + count + describeCountCondition(min, max, equals) + "）");
          failure.setData(Kv.by("matched", false).set("count", count).set("waitedMs", now - startedAt)
              .set("selector", selector).set("url", safeUrl(inst.page)));
          return failure;
        }
        inst.page.waitForTimeout(120);
      }
    });
  }

  private static String describeCountCondition(Integer min, Integer max, Integer equals) {
    StringBuilder sb = new StringBuilder("（要求");
    if (equals != null) {
      sb.append("等于 ").append(equals);
    }
    if (min != null) {
      sb.append(equals != null ? "、" : "").append("≥ ").append(min);
    }
    if (max != null) {
      sb.append((equals != null || min != null) ? "、" : "").append("≤ ").append(max);
    }
    return sb.append("）").toString();
  }

  // ==================== 表单状态 ====================

  /**
   * 读表单状态:每个控件的标签、值、可见性、禁用/只读、校验态,外加一份错误清单
   *
   * <p>
   * <b>为什么需要它</b>:填长表单时「这个值到底进没进框架的模型」是最难判断的事——用
   * {@code execute_js} 改 DOM 的值,页面上看着填好了,站点自己的预览页/提交内容里却可能是空的。
   * 有了这个命令,一次调用就能把整张表单读回来(包括每个字段的错误文案),不用每次手写一段 JS
   * 去遍历 {@code .ant-form-item}。密码字段的值一律不返回,只返回 {@code [redacted]}。
   *
   * @param selector      作用范围,默认整页({@code document})
   * @param includeHidden 是否包含不可见控件,默认 false
   * @param max           最多返回多少个控件,默认 200
   */
  public RespBodyVo getFormState(Long browserId, String selector, Boolean includeHidden, Integer max) {
    return withInstance(browserId, inst -> {
      JSONObject args = new JSONObject();
      args.put("selector", selector);
      args.put("includeHidden", includeHidden != null && includeHidden);
      args.put("max", max == null || max <= 0 ? 200 : max);
      Object result;
      try {
        result = inst.page.evaluate(FORM_STATE, args);
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("get_form_state 失败：" + briefMessage(e.getMessage()));
      }
      if (!(result instanceof Map)) {
        return RespBodyVo.fail("get_form_state 失败：页面没有返回表单信息");
      }
      Kv data = new Kv();
      data.putAll((Map) result);
      data.set("url", safeUrl(inst.page));
      data.set("scope", selector == null || selector.isBlank() ? "document" : selector);
      return RespBodyVo.ok(data);
    });
  }

  /**
   * 表单状态探针
   *
   * <p>标签的取法按优先级来:显式 {@code label[for]} / {@code aria-label} / 最近的表单项容器里的
   * {@code label} / 前一个兄弟节点 / {@code placeholder}——政务与后台系统的表单实现千差万别,只认一种
   * 写法会漏掉大半字段。
   */
  private static final String FORM_STATE = """
      (args) => {
        const scope = args.selector ? document.querySelector(args.selector) : document;
        if (!scope) return {error: 'scope-not-found', count: 0, fields: [], errors: []};
        const labelOf = (el) => {
          try {
            if (el.labels && el.labels.length) return (el.labels[0].innerText || '').replace(/\\s+/g, ' ').trim();
            const aria = el.getAttribute('aria-label');
            if (aria) return aria.trim();
            const item = el.closest('.ant-form-item, .form-item, .el-form-item, [class*="form-item"]');
            if (item) {
              const l = item.querySelector('label');
              if (l && l.innerText) return l.innerText.replace(/[:：*\\s]+$/g, '').replace(/\\s+/g, ' ').trim();
            }
            const prev = el.previousElementSibling;
            if (prev && prev.innerText) return prev.innerText.replace(/\\s+/g, ' ').trim().slice(0, 60);
            return el.getAttribute('placeholder') || null;
          } catch (e) { return null; }
        };
        // 校验态不能只看表单容器的类名:实测 DeepSeek 的 ds-select 把 ds-select--error 挂在**下拉组件自己**
        // 身上(外层 form-item 的类名干干净净),于是 get_form_state 报 errorCount=0 而字段明明是红的。
        // 只认「整词」形状的 error,免得把 errorBoundary 之类的类名当成校验失败。
        const errCls = (n) => {
          try {
            return /(?:^|[\\s_-])(?:has-|is-)?error(?:$|[\\s_-])/i.test(String((n && n.className) || ''));
          } catch (e) { return false; }
        };
        // 自定义下拉(antd / Element / ds-select)的真实取值在**显示节点**里,input 自己是空的:
        // 只报 input.value 会让调用方以为「这个必填项还没填」——实测在 ds-select 上就是这么卡住提交的。
        // 注意要从**父节点**往上找组件根:下拉自己的 input 类名(ds-select__input /
        // ant-select-selection-search-input)本身就含 select,从自己开始 closest 会立刻命中自己,
        // 然后一个显示节点都找不到(这条是被单元测试逼出来的)。
        const displayOf = (el) => {
          try {
            const holder = el.parentElement;
            const root = holder
              ? holder.closest('[class*="select"],[class*="picker"],[class*="combobox"]') : null;
            if (!root) return null;
            const nodes = root.querySelectorAll('[class*="selection-item"],[class*="select__select"],'
              + '[class*="select__value"],[class*="selected-item"],[class*="select-value"]');
            for (const n of nodes) {
              if (/placeholder/i.test(String(n.className || ''))) continue;
              const t = (n.innerText || '').replace(/\\s+/g, ' ').trim();
              if (t) return t;
            }
            return null;
          } catch (e) { return null; }
        };
        const fields = [];
        const controls = Array.from(scope.querySelectorAll('input,textarea,select,[role=combobox]'));
        for (const el of controls) {
          const type = (el.getAttribute('type') || el.tagName.toLowerCase()).toLowerCase();
          if (type === 'hidden' && !args.includeHidden) continue;
          const rect = el.getBoundingClientRect();
          const style = window.getComputedStyle(el);
          const visible = rect.width > 0 && rect.height > 0 && style.visibility !== 'hidden'
            && style.display !== 'none' && (el.offsetParent !== null || style.position === 'fixed');
          if (!visible && !args.includeHidden) continue;
          const item = el.closest('.ant-form-item, .form-item, .el-form-item, [class*="form-item"]');
          let error = null;
          if (item) {
            const message = item.querySelector('.ant-form-item-explain-error, [class*="error-message"], .error');
            if (message && message.innerText && message.innerText.trim()) error = message.innerText.trim();
          }
          const invalid = el.getAttribute('aria-invalid') === 'true' || errCls(item) || errCls(el) || errCls(el.parentElement);
          let value = el.value === undefined ? null : el.value;
          let valueFrom = 'dom';
          if (type === 'password') {
            value = '[redacted]';
          } else if (!value) {
            const shown = displayOf(el);
            if (shown) { value = shown; valueFrom = 'display'; }
          }
          fields.push({
            label: labelOf(el),
            id: el.id || null,
            name: el.getAttribute('name') || null,
            type: type,
            value: value,
            valueFrom: valueFrom,
            domValue: type === 'password' ? '[redacted]' : (el.value === undefined ? null : el.value),
            displayValue: type === 'password' ? '[redacted]' : (displayOf(el) || (el.tagName === 'SELECT' ? Array.from(el.selectedOptions, o => o.text).join(', ') : (el.getAttribute('role') === 'combobox' ? (el.value || el.innerText) : null))),
            selectedOptions: type === 'password' ? [] : Array.from(el.tagName === 'SELECT' ? el.selectedOptions :
              ((document.getElementById(el.getAttribute('aria-controls') || el.getAttribute('aria-owns')) || el).querySelectorAll('[aria-selected=true]')),
              o => ({text:(o.innerText || o.textContent || '').trim(),value:o.value === undefined ? o.getAttribute('data-value') : o.value})),
            popupId: el.getAttribute('aria-controls') || el.getAttribute('aria-owns'),
            validationMessage: el.validationMessage || (document.getElementById(el.getAttribute('aria-errormessage')) || {}).textContent || null,
            checked: typeof el.checked === 'boolean' ? el.checked : null,
            disabled: !!el.disabled,
            readOnly: !!el.readOnly,
            required: !!el.required || el.getAttribute('aria-required') === 'true',
            visible: visible,
            invalid: invalid,
            error: error,
            placeholder: el.getAttribute('placeholder') || null
          });
          if (fields.length >= args.max) break;
        }
        const errors = fields.filter(f => f.error || f.invalid)
          .map(f => ({label: f.label, id: f.id, error: f.error}));
        return {count: fields.length, errorCount: errors.length, errors: errors, fields: fields,
                truncated: fields.length >= args.max};
      }
      """;

  // ==================== 鼠标 ====================

  public RespBodyVo mouseMove(Long browserId, double x, double y) {
    return withInstance(browserId, inst -> {
      inst.page.mouse().move(x, y);
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo mouseDown(Long browserId, String button) {
    return withInstance(browserId, inst -> {
      inst.page.mouse().down(new Mouse.DownOptions().setButton(mouseButton(button)));
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo mouseUp(Long browserId, String button) {
    return withInstance(browserId, inst -> {
      inst.page.mouse().up(new Mouse.UpOptions().setButton(mouseButton(button)));
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo mouseWheel(Long browserId, double deltaY) {
    return withInstance(browserId, inst -> {
      inst.page.mouse().wheel(0, deltaY);
      return RespBodyVo.ok();
    });
  }

  /**
   * 按坐标真实鼠标点击(一条命令顶原来的 mouse_move + mouse_down + mouse_up 三条)
   *
   * <p>
   * 坐标是**视口坐标**(左上角为原点),与 {@code get_modals} 回的 {@code closePoint}、
   * {@code get_element_box} 回的盒子可以直接配合使用。
   *
   * <p>
   * 什么时候需要它:JS 派发 click 无效的按钮(ant-design 的 {@code Modal.confirm} 确定按钮、
   * 对话框右上角 ×)、被覆盖层挡住但确实要点到的元素、以及需要「真实事件序列」的场景
   * (pointerdown/mousedown/pointerup/mouseup/click 全套由浏览器发出)。
   */
  public RespBodyVo mouseClick(Long browserId, double x, double y, String button, Integer clickCount) {
    return withInstance(browserId, inst -> {
      Kv before = stateProbe(inst);
      try {
        inst.page.mouse().click(x, y, new Mouse.ClickOptions().setButton(mouseButton(button))
            .setClickCount(clickCount == null || clickCount <= 0 ? 1 : clickCount));
      } catch (PlaywrightException e) {
        return actionErrorOrEffect("mouse_click", before, inst, null, e,
            "mouse_click 失败：" + briefMessage(e.getMessage()));
      }
      return okWithReceipt(before, inst, "mouse_click", Kv.by("mode", "mouse").set("x", x).set("y", y));
    });
  }

  /**
   * 按选择器真实鼠标点击:元素滚进视口后点它的盒子中心
   *
   * <p>
   * 与 {@code click_element_by_selector mode:"mouse"} 等价,单独留一个命令是为了「一眼看出这次
   * 是真实鼠标点击」,不必记住 mode 的取值。
   */
  public RespBodyVo mouseClickBySelector(Long browserId, String selector, String button, Integer clickCount,
      Integer timeoutMs) {
    return withInstance(browserId, inst -> {
      Locator locator = inst.page.locator(selector).first();
      Kv before = stateProbe(inst);
      ActionOutcome outcome = new ActionOutcome();
      recordBlocker(locator, outcome);
      if (!mouseClickAt(locator, button, clickCount)) {
        return RespBodyVo.fail("mouse_click_by_selector 失败：拿不到元素盒子（选择器 " + selector
            + " 没有命中可见元素）" + blockerSuffix(locator));
      }
      outcome.mode = "mouse";
      outcome.record();
      return okWithReceipt(before, inst, "mouse_click_by_selector", outcome.extra);
    });
  }

  /** 真实鼠标点击某个元素(可指定键与次数);拿不到盒子返回 false */
  private static boolean mouseClickAt(Locator locator, String button, Integer clickCount) {
    try {
      Locator target = locator.first();
      try {
        target.scrollIntoViewIfNeeded(new Locator.ScrollIntoViewIfNeededOptions().setTimeout(2_000));
      } catch (PlaywrightException ignored) {
        // 滚不动也继续试
      }
      BoundingBox box = target.boundingBox();
      if (box == null || box.width <= 0 || box.height <= 0) {
        return false;
      }
      target.page().mouse().click(box.x + box.width / 2, box.y + box.height / 2,
          new Mouse.ClickOptions().setButton(mouseButton(button))
              .setClickCount(clickCount == null || clickCount <= 0 ? 1 : clickCount));
      return true;
    } catch (PlaywrightException e) {
      return false;
    }
  }

  // ==================== 截图与 PDF ====================

  /**
   * 页面截图
   *
   * <p>
   * 传了 index 或 selector 时只截该元素;否则截整页,可以用 clipX/clipY/clipWidth/clipHeight
   * 指定裁剪区域(四个都传才生效)。
   *
   * <p>
   * <b>默认落盘,不回 base64</b>:没给 {@code path} 时服务自己写到 {@code data/&lt;id&gt;/shot-N.png},
   * 只返回路径与可直接 GET 的 URL。理由是 base64 会把整张图塞进模型上下文——一次几十 KB,读几次就
   * 把上下文淹了,而定位与操作要的信息全在结构化文本里。确实需要内联图片时显式传 {@code inline:true}。
   *
   * <p>
   * <b>出图尺寸跟着视口策略走</b>(Playwright 的默认 {@code scale: device},按设备像素):
   * <ul>
   * <li>{@code browser.viewport=window}(默认):{@code devicePixelRatio} 是真实系统 DPI 比,
   * 图片像素 = CSS 视口 × 这个比值。实测(这台机器 DPI 缩放 150%,视口 1470x925)出图 <b>2205x1388</b> ——
   * 也就是屏幕上真实显示的物理像素,和图给视觉模型看是自洽的。要换算回 DOM 的 CSS 坐标,除以
   * {@code devicePixelRatio} 即可。</li>
   * <li>{@code browser.viewport=fixed / 宽x高}:那边 {@code deviceScaleFactor} 是 1.0,出图就是 CSS 视口
   * 那么大(实测 1484x1019),与 DOM 坐标 1:1。</li>
   * </ul>
   *
   * <p>
   * 想在这边用 {@code scale: css} 把图压回 CSS 像素是<b>做不到的</b>,不是没试:Playwright 的
   * {@code crPage.takeScreenshot} 是 {@code clip.scale /= (this._browserContext._options.deviceScaleFactor || 1)},
   * 除的是**上下文选项里**那个值,而它恰好被 {@code viewport: null} 禁止设置 —— 于是 {@code css}
   * 在这里退化成空操作(除 1)。所以「视口跟随窗口」与「CSS 像素截图」在 Playwright 里二选一:
   * 要后者就用 {@code browser.viewport=fixed}。
   */
  public RespBodyVo screenshot(Long browserId, String path, Boolean fullPage, Integer index, String selector,
      Double clipX, Double clipY, Double clipWidth, Double clipHeight, Boolean inline) {
    return screenshot(browserId, path, fullPage, index, selector, clipX, clipY, clipWidth, clipHeight, inline, null, false, false);
  }

  public RespBodyVo screenshot(Long browserId, String path, Boolean fullPage, Integer index, String selector,
      Double clipX, Double clipY, Double clipWidth, Double clipHeight, Boolean inline,
      Integer timeoutMs, Boolean force, Boolean fallbackToViewport) {
    return withInstance(browserId, inst -> {
      boolean probe = Boolean.TRUE.equals(force);
      if (index != null || (selector != null && !selector.isEmpty()))
        return elementScreenshot(inst, index, selector, path, inline, null, timeoutMs, probe);
      boolean wantInline = Boolean.TRUE.equals(inline);
      String target = path;
      if ((target == null || target.isEmpty()) && !wantInline) target = defaultShotPath(inst);
      boolean clip = clipX != null && clipY != null && clipWidth != null && clipHeight != null;
      String mode = clip ? "clip" : Boolean.TRUE.equals(fullPage) ? "fullPage" : "viewport";
      CapturePolicy.Result shot = CapturePolicy.run(inst, mode, probe, Boolean.TRUE.equals(fallbackToViewport), timeoutMs,
          (actual, timeout) -> {
            Page.ScreenshotOptions options = new Page.ScreenshotOptions().setFullPage(actual.equals("fullPage")).setTimeout(timeout);
            if (clip) options.setClip(clipX, clipY, clipWidth, clipHeight);
            return withHighlightHidden(inst, () -> inst.page.screenshot(options));
          });
      Kv data = shot.data(); describeCapture(inst, data, shot.ok());
      if (!shot.ok()) return captureFailure(data);
      data.set("size", shot.bytes().length);
      try {
        if (target != null && !target.isEmpty()) {
          ensureParent(target); Files.write(Paths.get(target), shot.bytes());
          data.set("path", target).set("url", shotUrl(inst, target));
        }
        if (wantInline) data.set("base64", Base64.getEncoder().encodeToString(shot.bytes())).set("inline", true);
        else data.set("inline", false).set("base64Omitted", true).set("note", "默认不返回 base64；需要内联图片时传 inline=true。");
        return RespBodyVo.ok(data);
      } catch (IOException error) {
        ((Kv) data.get("capture")).set("stage", "write-file");
        return captureFailure(data.set("screenshot_error", error.getMessage()));
      }
    });
  }

  /** 服务端自己给截图起的名:data/<id>/shot-N.png,N 只增不减 */
  private static String defaultShotPath(BrowserInstance inst) {
    return nextShotPath(dataDir(inst.id), inst.shotSeq);
  }

  static String nextShotPath(Path directory, AtomicInteger sequence) {
    Path candidate;
    do {
      candidate = directory.resolve("shot-" + sequence.incrementAndGet() + ".png");
    } while (Files.exists(candidate));
    return candidate.toString();
  }

  /** 落盘路径在 data/<id>/ 下时给出可直接 GET 的 URL,否则只报路径 */
  private static String shotUrl(BrowserInstance inst, String path) {
    try {
      Path file = Paths.get(path).toAbsolutePath().normalize();
      Path dir = dataDir(inst.id).toAbsolutePath().normalize();
      if (file.startsWith(dir)) {
        return "/" + DATA_DIR + "/" + inst.id + "/" + dir.relativize(file).toString().replace('\\', '/');
      }
    } catch (RuntimeException e) {
      log.debug("计算截图 URL 失败:{}", briefMessage(e.getMessage()));
    }
    return null;
  }

  /**
   * 只截一个元素,返回 data.path+data.url(默认)或 data.base64(inline=true)
   *
   * <p>
   * 和用 execute_js + canvas 抠图相比,这里走 Playwright 自己的截图,不受 canvas 跨域污染限制,
   * 验证码、二维码、图表这类"必须看图"的元素都能拿到。默认同样落盘不回 base64,理由见
   * {@link #screenshot}。
   */
  public RespBodyVo getElementScreenshot(Long browserId, Integer index, String selector, String path) {
    return getElementScreenshot(browserId, index, selector, path, null);
  }

  public RespBodyVo getElementScreenshot(Long browserId, Integer index, String selector, String path, Boolean inline) {
    return getElementScreenshot(browserId, index, selector, path, inline, null);
  }

  /** {@code frame} 非空时把选择器限定在指定 frame 里(验证码/二维码在跨域 iframe 里时要传) */
  public RespBodyVo getElementScreenshot(Long browserId, Integer index, String selector, String path,
      Boolean inline, String frame) {
    return withInstance(browserId, inst -> {
      return elementScreenshot(inst, index, selector, path, inline, frame);
    });
  }

  public RespBodyVo getElementScreenshot(Long browserId, Integer index, String selector, String path,
      Boolean inline, String frame, Integer timeoutMs, Boolean force) {
    return withInstance(browserId, inst -> {
      return elementScreenshot(inst, index, selector, path, inline, frame, timeoutMs, Boolean.TRUE.equals(force));
    });
  }

  private RespBodyVo elementScreenshot(BrowserInstance inst, Integer index, String selector, String path,
      Boolean inline) {
    return elementScreenshot(inst, index, selector, path, inline, null);
  }

  /** 同上,{@code frame} 非空时把选择器限定在指定 frame 里(验证码在跨域 iframe 里时要传) */
  private RespBodyVo elementScreenshot(BrowserInstance inst, Integer index, String selector, String path,
      Boolean inline, String frame) {
    return elementScreenshot(inst, index, selector, path, inline, frame, null, false);
  }

  private RespBodyVo elementScreenshot(BrowserInstance inst, Integer index, String selector, String path,
      Boolean inline, String frame, Integer timeoutMs, boolean force) {
    if (!force && inst.captureCooldownUntil > System.currentTimeMillis()) {
      Kv data = CapturePolicy.blocked(inst).set("capture", Kv.by("requestedMode", "element")
          .set("actualMode", "element").set("stage", "circuit-open").set("attempts", 0).set("elapsedMs", 0L));
      describeCapture(inst, data, false);
      return captureFailure(data);
    }
    Locator locator;
    ActionTarget resolved = null;
    String target;
    if (index != null) {
      locator = locatorOf(inst, index);
      target = "index=" + index;
      if (locator == null) {
        return RespBodyVo.fail("get_element_screenshot 索引越界: " + index + indexHint(inst));
      }
    } else if (selector != null && !selector.isEmpty()) {
      try {
        // 走动作类定位:验证码/二维码这类目标经常有隐藏副本(实测登录页的 [class*=qrcode] 命中 3 个),
        // 「挑第一个可见的」正是这里最需要的语义 —— 截到隐藏副本只会等满超时。
        resolved = resolveActionTarget(frameOf(inst, frame), selector, "get_element_screenshot");
        locator = resolved.locator;
      } catch (IllegalArgumentException e) {
        return RespBodyVo.fail("get_element_screenshot 失败：" + e.getMessage());
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(locateFailure("get_element_screenshot",
            "选择器 " + selector + frameSuffix(frame), e));
      }
      target = "selector=" + selector + frameSuffix(frame);
    } else {
      return RespBodyVo.fail("get_element_screenshot 需要 index 或 selector");
    }
    boolean wantInline = inline != null && inline;
    String file = path;
    if ((file == null || file.isEmpty()) && !wantInline) {
      file = defaultShotPath(inst);
    }
    try {
      // 元素截图是高亮层污染的重灾区:二维码/验证码正好是「必须看图」的元素,被彩色框压住就废了
      CapturePolicy.Result shot = CapturePolicy.run(inst, "element", force, false, timeoutMs,
          (mode, timeout) -> withHighlightHidden(inst, () -> locator.screenshot(new Locator.ScreenshotOptions().setTimeout(timeout))));
      Kv data = shot.data(); describeCapture(inst, data, shot.ok());
      if (!shot.ok()) return captureFailure(data);
      byte[] bytes = shot.bytes();
      data.set("size", bytes.length).set("target", target);
      if (resolved != null) {
        data.set(resolved.describe());
      }
      if (file != null && !file.isEmpty()) {
        ensureParent(file);
        Files.write(Paths.get(file), bytes);
        data.set("path", file);
        data.set("url", shotUrl(inst, file));
      }
      if (wantInline) {
        data.set("base64", Base64.getEncoder().encodeToString(bytes)).set("inline", true);
      } else {
        data.set("inline", false).set("base64Omitted", true).set("note",
            "默认不返回 base64:要看图请 GET data.url,确实需要内联再传 inline=true");
      }
      return RespBodyVo.ok(data);
    } catch (PlaywrightException e) {
      return RespBodyVo.fail(locateFailure("get_element_screenshot", target, e)
          + (resolved == null ? "" : resolved.failureSuffix()));
    } catch (IOException e) {
      return RespBodyVo.fail("get_element_screenshot 写文件失败：" + e.getMessage());
    }
  }

  public RespBodyVo pdf(Long browserId, String path) {
    return withInstance(browserId, inst -> {
      SharedBrowser browser = browserOf(inst);
      if (browser != null && browser.engine.isFirefox()) {
        // 与其让 Playwright 抛一句英文的「only supported in Chromium」,不如直接说清怎么改
        return RespBodyVo.fail("pdf 失败：PDF 导出只有 Chromium 支持，当前引擎是 firefox"
            + "（browser=firefox 或 browser.engine=firefox），需要 PDF 时请换成 Chromium 系的浏览器再 start："
            + "browser=chrome / browser=chromium / browser=edge");
      }
      String target = (path == null || path.isEmpty()) ? defaultPdfPath() : path;
      try {
        ensureParent(target);
        inst.page.pdf(new Page.PdfOptions().setPath(Paths.get(target)));
        return RespBodyVo.ok(Kv.by("path", target));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("pdf 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  // ==================== Cookie 与本地存储 ====================

  public RespBodyVo getCookies(Long browserId, String url) {
    return withInstance(browserId, inst -> {
      List<Cookie> cookies = (url == null || url.isEmpty()) ? inst.context.cookies() : inst.context.cookies(url);
      List<Kv> result = new ArrayList<>();
      for (Cookie cookie : cookies) {
        result.add(Kv.by("name", cookie.name).set("value", cookie.value).set("domain", cookie.domain)
            .set("path", cookie.path).set("expires", cookie.expires).set("httpOnly", cookie.httpOnly)
            .set("secure", cookie.secure).set("sameSite", cookie.sameSite == null ? null : cookie.sameSite.name()));
      }
      return RespBodyVo.ok(Kv.by("cookies", result).set("count", result.size()));
    });
  }

  public RespBodyVo setCookie(Long browserId, String name, String value, String url) {
    return withInstance(browserId, inst -> {
      Cookie cookie = new Cookie(name, value);
      if (url != null && !url.isEmpty()) {
        cookie.setUrl(url);
      }
      try {
        inst.context.addCookies(Arrays.asList(cookie));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("set_cookie 失败：" + briefMessage(e.getMessage()));
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo clearCookies(Long browserId) {
    return withInstance(browserId, inst -> {
      inst.context.clearCookies();
      return RespBodyVo.ok();
    });
  }

  /** key 为空时返回全部 localStorage 的 JSON 字符串 */
  public RespBodyVo getLocalStorage(Long browserId, String key) {
    return withInstance(browserId, inst -> {
      try {
        Object value = inst.page.evaluate("(key) => key ? localStorage.getItem(key) : JSON.stringify(localStorage)",
            key == null ? "" : key);
        return RespBodyVo.ok(Kv.by("value", value));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("get_local_storage 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  public RespBodyVo setLocalStorage(Long browserId, String key, String value) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.evaluate("([k, v]) => localStorage.setItem(k, v)", Arrays.asList(key, value));
        return RespBodyVo.ok();
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("set_local_storage 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  public RespBodyVo clearLocalStorage(Long browserId) {
    return withInstance(browserId, inst -> {
      try {
        inst.page.evaluate("() => localStorage.clear()");
        return RespBodyVo.ok();
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("clear_local_storage 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  // ==================== 浏览器设置 ====================

  public RespBodyVo setViewport(Long browserId, int width, int height) {
    return withInstance(browserId, inst -> {
      inst.page.setViewportSize(width, height);
      return RespBodyVo.ok(Kv.by("width", width).set("height", height));
    });
  }

  public RespBodyVo setGeolocation(Long browserId, double latitude, double longitude) {
    return withInstance(browserId, inst -> {
      try {
        inst.context.grantPermissions(Arrays.asList("geolocation"));
        inst.context.setGeolocation(new Geolocation(latitude, longitude));
        return RespBodyVo.ok();
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("set_geolocation 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  /**
   * Grant site permissions (for example microphone / camera for voice and video calls) to one origin
   *
   * <p>
   * The browser context is shared by all tasks, so the grant is scoped to a single origin, defaulting to
   * the current page's origin. Per-origin grants replace that origin's permission set (CDP
   * {@code Browser.grantPermissions} rejects everything not listed), so the launch-time defaults are
   * merged in to keep clipboard / notifications working on that site.
   *
   * @param permissions Playwright permission names, e.g. {@code microphone}, {@code camera}
   * @param origin      e.g. {@code http://localhost:18001}; null = current page origin
   */
  public RespBodyVo grantPermissions(Long browserId, List<String> permissions, String origin) {
    return withInstance(browserId, inst -> {
      String target = origin != null ? origin : originOf(inst.page.url());
      if (target == null) {
        return RespBodyVo.fail("grant_permissions failed: the current page has no http(s) origin (" + inst.page.url()
            + "); navigate to the target site first or pass origin explicitly");
      }
      SharedBrowser shared = browserOf(inst);
      boolean firefox = inst.externalBrowser == null && shared != null && shared.resolvedType.isFirefox();
      Set<String> granted = new LinkedHashSet<>(permissions);
      granted.addAll(firefox ? BrowserEngine.firefoxPermissions() : List.of("clipboard-read", "clipboard-write",
          "notifications"));
      try {
        inst.context.grantPermissions(new ArrayList<>(granted),
            new BrowserContext.GrantPermissionsOptions().setOrigin(target));
        return RespBodyVo.ok(Kv.by("origin", target).set("permissions", granted).set("requested", permissions)
            .set("note", "Granted on the shared browser context for this origin only"));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("grant_permissions failed: " + briefMessage(e.getMessage()));
      }
    });
  }

  /** scheme://host[:port] of an http(s) URL; null for about:blank, data:, file: and malformed URLs */
  static String originOf(String url) {
    if (url == null) {
      return null;
    }
    try {
      URI uri = new URI(url);
      String scheme = uri.getScheme();
      if (uri.getHost() == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
        return null;
      }
      return scheme.toLowerCase() + "://" + uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : "");
    } catch (URISyntaxException e) {
      return null;
    }
  }

  public RespBodyVo setOffline(Long browserId, boolean offline) {
    return withInstance(browserId, inst -> {
      inst.context.setOffline(offline);
      return RespBodyVo.ok(Kv.by("offline", offline));
    });
  }

  /** headersJson 形如 {"X-Key":"v"} */
  public RespBodyVo setHeaders(Long browserId, String headersJson) {
    return withInstance(browserId, inst -> {
      try {
        JSONObject obj = JSON.parseObject(headersJson);
        Map<String, String> headers = new LinkedHashMap<>();
        for (String key : obj.keySet()) {
          headers.put(key, String.valueOf(obj.get(key)));
        }
        inst.context.setExtraHTTPHeaders(headers);
        return RespBodyVo.ok(Kv.by("headers", headers));
      } catch (Exception e) {
        return RespBodyVo.fail("set_headers 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  /**
   * HTTP 基本认证凭据只能在上下文创建时设置,因此该接口会重建整个浏览器
   *
   * <p>
   * 浏览器是所有任务共用的,重建会换掉整个 Chrome 进程(其它任务的页签会一起消失),所以只允许在
   * 「当前只有一个任务」时调用。登录态在 profile 里,重建后还在。
   */
  public RespBodyVo setCredentials(Long browserId, String username, String password) {
    return withInstance(browserId, inst -> {
      if (inst.opts == null) {
        // opts 为空 = 这次浏览器是「自己拉进程 + CDP 接上」起来的。本机 Chrome 与 Edge **都**走这条
        // (Chrome 走 CDP 是默认行为,不再只在「用户自己的 profile」时才走),所以原因不能再说成
        // 「用用户自己的 Chrome profile」——那样会把 browser=chrome 的调用方引到一个不存在的开关上。
        SharedBrowser shared = browserOf(inst);
        String which = shared == null ? "本机 Chrome / Edge" : "browser=" + shared.resolvedType.id();
        return RespBodyVo.fail("set_credentials 失败：当前浏览器走的是「自己拉进程 + CDP 接入」这条启动路径（"
            + which + "），HTTP 认证凭据只能在 Playwright 创建上下文时设置，这条路径上没法重建上下文；"
            + "需要 HTTP 基本认证时改用 browser=chromium（内置 Chromium，走持久化上下文那条路）或 browser=firefox");
      }
      if (INSTANCES.size() > 1) {
        return RespBodyVo.fail("set_credentials 会重建整个浏览器，而所有任务共用同一个浏览器与 profile；请先 close 掉其它任务再试");
      }
      inst.opts.setHttpCredentials(new HttpCredentials(username, password));
      restartContext(inst);
      return RespBodyVo.ok(Kv.by("restarted", true));
    });
  }

  /** colorScheme 取 light / dark / no-preference */
  public RespBodyVo setMedia(Long browserId, String colorScheme) {
    return withInstance(browserId, inst -> {
      try {
        ColorScheme scheme = "dark".equalsIgnoreCase(colorScheme) ? ColorScheme.DARK
            : "light".equalsIgnoreCase(colorScheme) ? ColorScheme.LIGHT : ColorScheme.NO_PREFERENCE;
        inst.page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(scheme));
        return RespBodyVo.ok(Kv.by("colorScheme", scheme.name()));
      } catch (PlaywrightException e) {
        return RespBodyVo.fail("set_media 失败：" + briefMessage(e.getMessage()));
      }
    });
  }

  // ==================== 弹窗 / 控制台 ====================

  /**
   * 读最近一次弹窗
   *
   * <p>
   * 弹窗记录不会自动清除,所以它可能来自很早以前的一次操作。data.dialog 里带 seq 与
   * timestamp,客户端可以据此判断是不是新弹窗;consume 为 true 时读后即清,下一次读只会 返回这之后新产生的弹窗(推荐在每次提交动作前
   * consume 一次,避免把旧弹窗当成新结果)。
   */
  public RespBodyVo getDialog(Long browserId, Boolean consume) {
    return withInstance(browserId, inst -> {
      Kv dialog = inst.lastDialog;
      if (consume != null && consume) {
        inst.lastDialog = null;
      }
      if (dialog == null) {
        return RespBodyVo.ok(Kv.by("dialog", null));
      }
      return RespBodyVo.ok(Kv.by("dialog", dialog));
    });
  }

  /** 清空弹窗记录,返回 data.cleared */
  public RespBodyVo clearDialog(Long browserId) {
    return withInstance(browserId, inst -> {
      boolean cleared = inst.lastDialog != null;
      inst.lastDialog = null;
      return RespBodyVo.ok(Kv.by("cleared", cleared));
    });
  }

  /** dismiss 为 true 时后续弹窗自动取消,默认自动确认 */
  public RespBodyVo setDialogBehavior(Long browserId, boolean dismiss) {
    return withInstance(browserId, inst -> {
      inst.dismissDialogs = dismiss;
      return RespBodyVo.ok(Kv.by("dismiss", dismiss));
    });
  }

  // ==================== DOM 弹窗(与上面的原生 alert/confirm 是两回事) ====================

  /**
   * 页面上当前可见的 DOM 弹窗
   *
   * <p>
   * <b>和 {@code get_dialog} 的区别</b>:那个是浏览器**原生**对话框({@code window.alert/confirm/prompt}),
   * 由 Playwright 的事件接住;这里是页面里的 **DOM 弹窗**——ant-design 的 {@code .ant-modal-wrap}、
   * 各类 {@code [role=dialog]}、以及「用户服务协议」这类自定义遮罩层({@code .agreement-container})。
   * 两者名字相近但完全不是一回事,以前只有前者,于是「页面上明明有个弹窗挡着」在接口里是看不见的。
   *
   * <p>
   * 返回的每一项都带 {@code buttons}(按钮文本)、{@code rect} 和 {@code closePoint}(右上角 × 的
   * 视口坐标,可直接喂给 {@code mouse_click}),以及 {@code coveredHint} 需要的信息。
   */
  public RespBodyVo getModals(Long browserId) {
    return withInstance(browserId, inst -> {
      Kv probe = modalProbe(inst);
      if (probe == null) {
        return RespBodyVo.fail("get_modals 失败：读取页面弹窗失败");
      }
      return RespBodyVo.ok(probe);
    });
  }

  /**
   * 页面上可见的弹窗清单(DOM 顺序:旧的在前,最顶层/最新的是最后一个)
   *
   * <p>
   * <b>为什么要加通用兜底</b>:原来只认框架专用的类名({@code .ant-modal-wrap} / {@code .el-dialog} /
   * {@code .layui-layer} …),而企业微信自己的弹窗用的是 {@code qui_dialog} / {@code ww_dialog} /
   * {@code .mall_invoice_dialog_container} 这类自有类名 —— 一个都命中不了,于是 {@code count:0} 被理解成
   * 「没有弹窗」,继续去点被它挡住的元素。这种**假阴性比假阳性危险**:假阳性是多看一条,假阴性是把人误导到
   * 错的方向。所以这里在框架选择器之后补两轮启发式扫描(类名线索 + 几何线索)。
   *
   * <p>
   * 每条结果都带 {@code matchedBy},调用方据此判断置信度:{@code selector:…} 是框架/类名直接命中,
   * {@code heuristic:class-name} 是类名里有 dialog/modal/popup 这类词,{@code heuristic:fixed-overlay}
   * 是「可见 + 够大 + fixed 或高 z-index」的几何兜底。
   */
  private static final String MODALS_PROBE = """
      () => {
        const vis = (el) => {
          if (!el) return false;
          const cs = getComputedStyle(el);
          const r = el.getBoundingClientRect();
          return cs.display !== 'none' && cs.visibility !== 'hidden' && cs.opacity !== '0'
            && r.width > 0 && r.height > 0;
        };
        const text = (el) => el ? (el.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 80) : null;
        const center = (el) => {
          const r = el.getBoundingClientRect();
          return [Math.round(r.left + r.width / 2), Math.round(r.top + r.height / 2)];
        };
        const classOf = (el) => (typeof el.className === 'string' ? el.className : '')
          || (el.className && el.className.baseVal) || '';
        const vw = window.innerWidth;
        const vh = window.innerHeight;
        // 整页遮罩(scrim):面积几乎等于视口、没有文字也没有按钮。它是「挡着点击的东西」,但不是
        // 「要关的弹窗」,所以既不算进 modals,也不该被 close_modal 当成目标;真弹窗自己那一份
        // 用 hasMask 记一笔,方便判断「这层遮罩是不是它的」
        const covers = Array.from(document.querySelectorAll('div,section,aside,span'))
          .filter(el => {
            // 先用一次 getBoundingClientRect 做几何筛,再对通过的做样式解析。
            // 顺序反过来的代价很实在:整页遮罩极少,而 div/section/aside/span 动辄成千上万,
            // 先调 getComputedStyle 等于给**每个**元素都付一次样式解析 —— 这是 get_modals
            // 在管理后台类页面上最贵的一步。两条判据都仍然要过,只是换了个更省的顺序。
            const r = el.getBoundingClientRect();
            if (r.width < vw * 0.8 || r.height < vh * 0.8) return false;
            if (!vis(el)) return false;
            return (el.innerText || '').trim().length < 40
              && !el.querySelector('button, input[type=button], input[type=submit], [class*=btn]');
          });
        // 用 Set 做归属判断:covers 可能有几十条,而 isCover 会对每个候选弹窗调一次,
        // 原来是 O(covers) 的 indexOf。
        const coverSet = new Set(covers);
        const isCover = (el) => coverSet.has(el);
        const hasMask = (el) => covers.some(m => m !== el && !m.contains(el) && !el.contains(m));
        // 按钮文本要「像按钮」:非 ASCII 文字(中文等),或者 3 个字母以上的英文词。
        // 这一条把误报挡在外面:选座的 A/B/C/D/F、加减号、数字、× 都不是按钮
        const looksLikeButton = (label) => /[^\\x00-\\x7F]/.test(label) || /^[A-Za-z][A-Za-z0-9]{2,13}$/.test(label);
        /**
         * 弹窗里的按钮 —— 只认框架类名是不够的。
         *
         * 实测 12306 的确认框按钮是 <a id="qr_submit_id" class="btn92s">确认</a>:既不是 button,
         * 也没有 role=button,更不是 .ant-btn,于是老选择器给出 buttons:[],close_modal 连「确认」
         * 都点不到,只能退回手写 JS。所以这里放宽到「class 里带 btn / id 以 _id 结尾 / 带 onclick」
         * 的锚元素,并在一个都没认出来时兜底扫「短文本 + 可点」的锚。
         */
        const BUTTON_SELECTOR = 'button, input[type=button], input[type=submit], input[type=reset], '
          + '[role=button], [class*=btn], .ant-btn, .el-button, .layui-layer-btn a, .vxe-button, '
          + 'a[id$=_id], a[onclick]';
        const collectButtons = (el) => {
          const found = [];
          const push = (b, matchedBy) => {
            if (!vis(b)) return;
            const label = ((b.innerText || b.value || '').trim().replace(/\\s+/g, '')).slice(0, 12);
            if (!label || !looksLikeButton(label)) return;
            const point = center(b);
            if (found.some(f => f.label === label
              && Math.abs(f.point[0] - point[0]) < 3 && Math.abs(f.point[1] - point[1]) < 3)) return;
            found.push({
              label: label, point: point, tag: b.tagName.toLowerCase(), id: b.id || null,
              className: classOf(b).slice(0, 80), matchedBy: matchedBy
            });
          };
          el.querySelectorAll(BUTTON_SELECTOR).forEach(b => push(b, 'selector'));
          if (!found.length) {
            el.querySelectorAll('a, span, div, em').forEach(b => {
              const label = ((b.innerText || '').trim().replace(/\\s+/g, ''));
              if (!label || label.length > 8 || !looksLikeButton(label)) return;
              if (b.querySelector('a, span, div, em')) return;
              const clickable = !!b.id || !!b.getAttribute('onclick')
                || /^javascript:/i.test(b.getAttribute('href') || '')
                || getComputedStyle(b).cursor === 'pointer';
              if (clickable) push(b, 'fallback-anchor');
            });
          }
          return found;
        };
        const describe = (el, kind, matchedBy) => {
          const titleEl = el.querySelector('.ant-modal-title, .ant-modal-confirm-title, .ant-drawer-title, [class*=title]');
          const buttons = collectButtons(el);
          const closeEl = el.querySelector('.ant-modal-close, .ant-modal-close-x, [aria-label=Close], [class*=close]');
          const r = el.getBoundingClientRect();
          const cs = getComputedStyle(el);
          const zIndex = parseInt(cs.zIndex, 10);
          const overlayish = cs.position === 'fixed' || cs.position === 'absolute' || (!isNaN(zIndex) && zIndex > 50);
          const mask = hasMask(el);
          const hasContent = buttons.length > 0 || !!titleEl || !!closeEl;
          const cover = isCover(el);
          return {
            kind: kind,
            matchedBy: matchedBy,
            confidence: matchedBy.indexOf('selector:') === 0 ? 'strict' : 'heuristic',
            className: classOf(el).slice(0, 200),
            id: el.id || null,
            title: text(titleEl),
            text: text(el).slice(0, 80),
            buttons: buttons.map(b => b.label),
            buttonPoints: buttons,
            hasClose: !!closeEl,
            closePoint: closeEl && vis(closeEl) ? center(closeEl) : null,
            // blocking = 「它正挡着页面」的判据:本身像个悬浮框(有按钮/标题/关闭)才成立。
            // **不能只看「页面上有遮罩」**:那样一个 sticky 页头也会因为「别处有 mask」被算成 blocking
            // (实测 12306 的 .header 就是这样混进来的),而页头永远不是要关的弹窗。
            blocking: overlayish && hasContent,
            overlayish: overlayish,
            hasContent: hasContent,
            hasMask: mask,
            isCover: cover,
            rect: [Math.round(r.left), Math.round(r.top), Math.round(r.width), Math.round(r.height)],
            zIndex: getComputedStyle(el).zIndex
          };
        };
        const modals = [];
        // 同一个弹窗会被多个选择器命中(ant 的弹窗里就有 role=dialog),所以收集时要去重:
        // 已经收过的元素、以及被已收元素包住的元素都不再单独算一个,否则一个弹窗会数成两个
        const seen = [];
        /**
         * 这是「页面自己的框架」而不是浮层吗
         *
         * <p>整宽 + 很扁 = 吸顶页头 / 页脚 / 提示条。它们常常也是 `position:fixed` + 高 z-index,
         * 于是几何兜底会把它们当弹窗列出来(实测 12306 查询页的 `.header` 就是这样混进来的,
         * 而且因为按 DOM 顺序取最后一条,`top` 正好落在它身上)。判据只用宽度与高度,不看类名 ——
         * 类名是最不可靠的那一环。
         */
        const isPageChrome = (el) => {
          const r = el.getBoundingClientRect();
          return r.width >= vw * 0.98 && r.height <= vh * 0.25;
        };
        const add = (el, kind, matchedBy) => {
          if (!vis(el)) return;
          if (el.id === 'playwright-highlight-container') return;
          if (el.tagName === 'HTML' || el.tagName === 'BODY') return;
          for (const s of seen) {
            if (s === el || s.contains(el) || el.contains(s)) return;
          }
          const described = describe(el, kind, matchedBy);
          // 「整页遮罩」不是弹窗;「整宽的页面框架」(页头/页脚/吸顶条)也不是;**静态的提示条**同样不是。
          // 判据分两层,顺序不能反:静态元素(overlayish=false)先被挡掉,免得把 .tips-txt 这类静态提示
          // 当成弹窗;固定的整宽条再被 isPageChrome 挡掉,免得把页头当成弹窗。
          // 反过来说,「没有类名线索、fixed、里面什么都没有」的浮层必须留下 —— 那正是几何兜底存在的理由。
          if (described.isCover) return;
          if (described.confidence === 'heuristic' && !described.hasContent
            && !(described.overlayish && !isPageChrome(el))) return;
          seen.push(el);
          modals.push(described);
        };
        // 第一轮:框架专用选择器(最高置信度)
        const FRAMEWORK = [
          ['.ant-modal-wrap, .ant-drawer-open', 'ant-modal'],
          ['.agreement-container, [class*=agreement]', 'agreement'],
          ['[role=dialog], [role=alertdialog], .el-dialog, .vxe-modal--wrapper, .layui-layer', 'dialog']
        ];
        for (const [selector, kind] of FRAMEWORK) {
          document.querySelectorAll(selector).forEach(el => add(el, kind, 'selector:' + selector));
        }
        // 第二轮:类名线索。企业微信 / 微信系的弹窗用的是 qui_dialog / ww_dialog / xxx_dialog_container
        // 这类自有类名,选择器命中不了,但类名里有 dialog/modal/popup 这样的词
        const CLASS_HINT = /(dialog|modal|popup|pop-box|popover|overlay|mask|drawer|lightbox|confirm|tips?|alert)/i;
        const bigEnough = (el) => {
          const r = el.getBoundingClientRect();
          return r.width >= 120 && r.height >= 50;
        };
        // 只保留「最内层」的候选:包住另一个候选的元素通常是整页遮罩,真正带标题和按钮的是它里面那个。
        // 不加这一层的话,整页 mask 会先把真弹窗吃掉(contains 去重会认为真弹窗已经被收过)。
        const innermost = (candidates) => candidates.filter(
          el => !candidates.some(other => other !== el && el.contains(other)));
        const classCandidates = Array.from(document.querySelectorAll('div,section,aside,dialog,form,ul'))
          .filter(el => CLASS_HINT.test(classOf(el)) && vis(el) && bigEnough(el));
        let heuristicCount = 0;
        for (const el of innermost(classCandidates)) {
          if (heuristicCount >= 12) break;
          add(el, 'class-hint', 'heuristic:class-name');
          heuristicCount++;
        }
        // 第三轮:几何兜底。可见 + 面积够大 + (position:fixed 或 z-index 高于阈值)
        const Z_THRESHOLD = 50;
        const MIN_W = 150;
        const MIN_H = 60;
        const geo = Array.from(document.querySelectorAll('div,section,aside,dialog'))
          .filter(el => {
            if (el.id === 'playwright-highlight-container') return false;
            const cs = getComputedStyle(el);
            if (cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0') return false;
            const r = el.getBoundingClientRect();
            if (r.width < MIN_W || r.height < MIN_H) return false;
            const z = parseInt(cs.zIndex, 10);
            return cs.position === 'fixed' || (!isNaN(z) && z > Z_THRESHOLD);
          });
        for (const el of innermost(geo)) {
          if (heuristicCount >= 24) break;
          add(el, 'heuristic', 'heuristic:fixed-overlay');
          heuristicCount++;
        }
        // 后出现的通常是后弹出来的。但「最顶层」本来按 DOM 顺序取最后一条,实测会被页头/提示条这种
        // 假阳性顶掉,所以优先取最后一条 blocking 的,没有再退回最后一条
        const blocking = modals.filter(m => m.blocking);
        const strictCount = modals.filter(m => m.confidence === 'strict').length;
        return {
          covers: covers.slice(0, 24).map(el => {
            const r = el.getBoundingClientRect(), cs = getComputedStyle(el);
            return {kind:'cover-candidate', matchedBy:'heuristic:viewport-cover', diagnosticOnly:true,
              tag:el.tagName, id:(el.id || '').slice(0,120), className:classOf(el).slice(0,120),
              rect:[Math.round(r.left),Math.round(r.top),Math.round(r.width),Math.round(r.height)],
              zIndex:cs.zIndex, pointerEvents:cs.pointerEvents};
          }),
          coversTruncated: covers.length > 24,
          count: modals.length,
          countStrict: strictCount,
          countHeuristic: modals.length - strictCount,
          countBlocking: blocking.length,
          modals: modals,
          top: blocking.length ? blocking[blocking.length - 1]
            : (modals.length ? modals[modals.length - 1] : null),
          topIsBlocking: blocking.length > 0,
          scannedBy: ['selector', 'heuristic:class-name', 'heuristic:fixed-overlay'],
          note: modals.length
            ? 'modals 按 DOM 顺序排列,top 是最后一条 blocking 的(没有 blocking 时才是最后一条);关它用 close_modal。'
              + '每条都带 matchedBy 说明命中来源:selector:… 置信度最高,heuristic:… 是启发式兜底;'
              + 'confidence(strict/heuristic)、blocking(是否真的挡着页面)、buttons(含非框架的自有按钮,'
              + '例如 <a class="btn92s">确认</a>)与 buttonPoints(可点坐标)是判断「该点哪个」的依据'
            : '当前没有可见的 DOM 弹窗(已跑过框架选择器 + 类名线索 + 几何兜底三轮扫描,整页遮罩不算弹窗;'
              + 'get_dialog 看的是原生 alert/confirm,两者不同)'
        };
      }
      """;

  /**
   * 读弹窗:主 frame 与每个 iframe 各扫一遍,iframe 里的坐标换算到主页面视口
   *
   * <p>
   * <b>为什么必须扫 iframe</b>:主站把第三方控制台套在 iframe 里时,控制台自己的弹窗(确认框、协议层)
   * 也在那个 frame 的文档里。只扫顶层文档同样会得到 {@code count:0} 的假阴性,而那个弹窗照样挡着点击。
   *
   * <p>
   * 坐标换算:{@code getBoundingClientRect} 在 frame 里给的是**相对该 frame 视口**的坐标,而
   * {@code ElementHandle.boundingBox()} 给的是 iframe 元素**相对主 frame 视口**的位置(嵌套也已经是累加的),
   * 两者相加就是可以直接喂给 {@code mouse_click} 的主页面坐标。
   */
  private static Kv modalProbe(BrowserInstance inst) {
    Kv merged = new Kv();
    List<Kv> modals = new ArrayList<>();
    List<Kv> covers = new ArrayList<>();
    boolean coversTruncated = false;
    List<String> errors = new ArrayList<>();
    boolean any = false;
    List<DomService.FrameNode> nodes;
    try {
      nodes = DomService.frameTree(inst.page);
    } catch (PlaywrightException e) {
      return null;
    }
    for (int ordinal = 0; ordinal < nodes.size(); ordinal++) {
      DomService.FrameNode node = nodes.get(ordinal);
      Kv probe;
      try {
        Object raw = node.frame.evaluate(MODALS_PROBE);
        if (!(raw instanceof Map)) {
          continue;
        }
        probe = new Kv();
      probe.putAll((Map<?, ?>) raw);
      } catch (PlaywrightException e) {
        errors.add("frame[" + ordinal + "]: " + briefMessage(e.getMessage()));
        continue;
      }
      any = true;
      double[] offset = ordinal == 0 ? new double[] {0, 0} : frameOffset(node.frame);
      coversTruncated |= Boolean.TRUE.equals(probe.get("coversTruncated"));
      if (probe.get("covers") instanceof List<?> candidates) {
        for (Object candidate : candidates) {
          if (covers.size() >= 24) { coversTruncated = true; break; }
          if (candidate instanceof Map<?, ?> fields) {
            Kv cover = new Kv();
            cover.putAll(fields);
            shiftPoints(cover, offset);
            cover.set("frameIndex", ordinal);
            covers.add(cover);
          }
        }
      }
      Object rawModals = probe.get("modals");
      if (!(rawModals instanceof List)) {
        continue;
      }
      for (Object item : (List<?>) rawModals) {
        if (!(item instanceof Map)) {
          continue;
        }
        Kv modal = new Kv();
          modal.putAll((Map<?, ?>) item);
        if (ordinal > 0) {
          shiftPoints(modal, offset);
          modal.set("frameIndex", ordinal).set("frameUrl", safeFrameUrl(node.frame));
        } else {
          modal.set("frameIndex", 0);
        }
        modals.add(modal);
      }
      if (ordinal == 0) {
        merged.set("note", probe.get("note")).set("scannedBy", probe.get("scannedBy"));
      }
    }
    if (!any) {
      return null;
    }
    int strict = 0;
    int blocking = 0;
    Kv top = null;
    for (Kv modal : modals) {
      boolean strictHit = "strict".equals(modal.getStr("confidence"));
      boolean blocks = Boolean.TRUE.equals(modal.get("blocking"));
      if (strictHit) {
        strict++;
      }
      if (blocks) {
        blocking++;
        // 「最顶层」优先取最后一条真的挡着页面的:按 DOM 顺序取最后一条会被页头/提示条顶掉
        top = modal;
      }
    }
    if (top == null && !modals.isEmpty()) {
      top = modals.get(modals.size() - 1);
    }
    merged.set("covers", covers).set("coversTruncated", coversTruncated).set("count", modals.size()).set("countStrict", strict).set("countHeuristic", modals.size() - strict)
        .set("countBlocking", blocking).set("modals", modals).set("top", top)
        .set("topIsBlocking", top != null && Boolean.TRUE.equals(top.get("blocking")));
    if (!errors.isEmpty()) {
      merged.set("frameErrors", errors);
    }
    return merged;
  }

  /** iframe 元素在主 frame 视口里的位置;取不到时按 0 处理 */
  private static double[] frameOffset(Frame frame) {
    try {
      com.microsoft.playwright.ElementHandle handle = frame.frameElement();
      if (handle == null) {
        return new double[] {0, 0};
      }
      BoundingBox box = handle.boundingBox();
      return box == null ? new double[] {0, 0} : new double[] {box.x, box.y};
    } catch (PlaywrightException e) {
      return new double[] {0, 0};
    }
  }

  /** 把 frame 内坐标平移到主页面视口坐标:rect / closePoint / buttonPoints[].point */
  @SuppressWarnings("unchecked")
  private static void shiftPoints(Kv modal, double[] offset) {
    Object rect = modal.get("rect");
    if (rect instanceof List && ((List<Object>) rect).size() >= 2) {
      List<Object> values = (List<Object>) rect;
      values.set(0, asInt(values.get(0)) + (int) Math.round(offset[0]));
      values.set(1, asInt(values.get(1)) + (int) Math.round(offset[1]));
      modal.set("rect", values);
    }
    Object closePoint = modal.get("closePoint");
    if (closePoint instanceof List) {
      modal.set("closePoint", shiftPoint((List<Object>) closePoint, offset));
    }
    Object points = modal.get("buttonPoints");
    if (points instanceof List) {
      for (Object entry : (List<Object>) points) {
        if (entry instanceof Map) {
          Map<String, Object> map = (Map<String, Object>) entry;
          Object point = map.get("point");
          if (point instanceof List) {
            map.put("point", shiftPoint((List<Object>) point, offset));
          }
        }
      }
    }
  }

  private static List<Object> shiftPoint(List<Object> point, double[] offset) {
    if (point.size() < 2) {
      return point;
    }
    List<Object> shifted = new ArrayList<>(point);
    shifted.set(0, asInt(point.get(0)) + (int) Math.round(offset[0]));
    shifted.set(1, asInt(point.get(1)) + (int) Math.round(offset[1]));
    return shifted;
  }

  /**
   * 关掉一个 DOM 弹窗
   *
   * <p>
   * <b>为什么必须有这个命令</b>:实测 ant-design 的 {@code Modal.confirm}「确定/取消」和对话框右上角
   * 的 × **只认真实鼠标事件**,JS 派发 click(甚至元素原生 {@code el.click()})完全无效——点了没反应、
   * 弹窗不关,而接口照样回成功。反复点还会把确认框一层层叠起来(实测叠到 16 个),之后所有
   * 「取第一个可见弹窗」的逻辑都在操作最老的那个。所以这里**一律用真实鼠标**点,并且点完**校验**
   * 弹窗数量是否真的减少了,把结果如实写进回执。
   *
   * @param which  选哪个弹窗:{@code top}(默认,最后一个弹出来的)、{@code first}(最早那个)、
   *               {@code all}(依次关掉全部)、{@code class:<子串>}(按 className 子串匹配,例如
   *               {@code class:mall_invoice_dialog_container});很多站点的弹窗既没有标题、也没有
   *               {@code role=dialog},只能靠类名认
   * @param title  按标题/文本子串匹配(给了就以它为准,忽略 which)
   * @param button 点哪个按钮:不给则优先右上角 ×,其次「取消/关闭/知道了/我接受」这类非提交按钮;
   *               要给就写按钮文本(空格会被忽略,如 {@code 确定}、{@code 我接受})
   * @return {@code {closed, countBefore, countAfter, clicked, closedAll}}
   */
  public RespBodyVo closeModal(Long browserId, String which, String title, String button) {
    return withInstance(browserId, inst -> {
      Kv before = modalProbe(inst);
      if (before == null) {
        return RespBodyVo.fail("close_modal 失败：读取页面弹窗失败");
      }
      int countBefore = asInt(before.get("count"));
      if (countBefore == 0) {
        return RespBodyVo.ok(Kv.by("closed", false).set("countBefore", 0).set("countAfter", 0)
            .set("note", "当前没有可见的 DOM 弹窗,无需关闭"));
      }
      String mode = which == null || which.isBlank() ? "top" : which.trim().toLowerCase(java.util.Locale.ROOT);
      List<Kv> targets = pickModals(before, mode, title);
      if (targets.isEmpty()) {
        return RespBodyVo.fail("close_modal 失败：没有匹配的弹窗（" + (mode.startsWith("class:")
            ? "className 含「" + mode.substring("class:".length()) + "」的弹窗不存在"
            : "标题/文本含「" + title + "」的弹窗不存在")
            + ",当前共 " + countBefore + " 个,用 get_modals 看清单（每项都有 className 与 matchedBy））");
      }
      List<Kv> clicked = new ArrayList<>();
      for (Kv target : targets) {
        Kv hit = clickModalButton(inst, target, button);
        if (hit != null) {
          clicked.add(hit);
        }
        // 关掉一个就重新探一次:数量真的减少了才算成功
        if (!"all".equals(mode)) {
          break;
        }
        Kv now = modalProbe(inst);
        if (now == null || asInt(now.get("count")) == 0) {
          break;
        }
      }
      Kv after = modalProbe(inst);
      int countAfter = after == null ? countBefore : asInt(after.get("count"));
      boolean closed = countAfter < countBefore;
      Kv data = Kv.by("closed", closed).set("countBefore", countBefore).set("countAfter", countAfter)
          .set("clicked", clicked).set("closedAll", countAfter == 0).set("which", mode);
      if (title != null && !title.isBlank()) {
        data.set("title", title);
      }
      if (!closed) {
        data.set("hint", "点了按钮但弹窗数量没减少:该弹窗可能只认真实鼠标事件、或点中的不是它的关闭按钮。"
            + "用 get_modals 拿 closePoint / buttonPoints,再直接 mouse_click 那个坐标");
      }
      return RespBodyVo.ok(data);
    });
  }

  /** 按 which/title 选出要关的弹窗 */
  @SuppressWarnings("unchecked")
  private static List<Kv> pickModals(Kv probe, String which, String title) {
    List<Kv> all = new ArrayList<>();
    Object raw = probe.get("modals");
    if (raw instanceof List) {
      for (Object item : (List<Object>) raw) {
        if (item instanceof Map) {
          Kv modal = new Kv();
          modal.putAll((Map<?, ?>) item);
          all.add(modal);
        }
      }
    }
    if (title != null && !title.isBlank()) {
      String needle = title.replaceAll("\\s+", "");
      List<Kv> matched = new ArrayList<>();
      for (Kv modal : all) {
        String haystack = String.valueOf(modal.getStr("title")) + String.valueOf(modal.getStr("text"));
        if (haystack.replaceAll("\\s+", "").contains(needle)) {
          matched.add(modal);
        }
      }
      return matched;
    }
    // class:<子串>:很多站点的弹窗既没有标题也没有 role=dialog,只能靠类名认
    // (企业微信/微信系用 qui_dialog / ww_dialog / xxx_dialog_container 这类自有类名)
    if (which != null && which.startsWith("class:")) {
      String needle = which.substring("class:".length()).trim().toLowerCase(java.util.Locale.ROOT);
      if (needle.isEmpty()) {
        return new ArrayList<>();
      }
      List<Kv> matched = new ArrayList<>();
      for (Kv modal : all) {
        String className = String.valueOf(modal.getStr("className")).toLowerCase(java.util.Locale.ROOT);
        if (className.contains(needle)) {
          matched.add(modal);
        }
      }
      return matched;
    }
    if ("all".equals(which)) {
      return all;
    }
    if ("first".equals(which)) {
      return all.isEmpty() ? all : List.of(all.get(0));
    }
    return all.isEmpty() ? all : List.of(all.get(all.size() - 1));
  }

  /** 真实鼠标点弹窗里的一个按钮;成功返回点了什么 */
  @SuppressWarnings("unchecked")
  private static Kv clickModalButton(BrowserInstance inst, Kv modal, String button) {
    List<Kv> points = new ArrayList<>();
    Object rawButtons = modal.get("buttonPoints");
    if (rawButtons instanceof List) {
      for (Object item : (List<Object>) rawButtons) {
        if (item instanceof Map) {
          Kv entry = new Kv();
          entry.putAll((Map<?, ?>) item);
          points.add(entry);
        }
      }
    }
    Kv chosen = null;
    if (button != null && !button.isBlank()) {
      String wanted = button.replaceAll("\\s+", "");
      for (Kv entry : points) {
        if (wanted.equals(String.valueOf(entry.getStr("label")).replaceAll("\\s+", ""))) {
          chosen = entry;
          break;
        }
      }
      if (chosen == null) {
        // 指定的按钮不存在:退回默认策略,但把这件事说清楚
        chosen = defaultModalButton(modal, points);
      }
    } else {
      chosen = defaultModalButton(modal, points);
    }
    if (chosen == null) {
      return null;
    }
    Object point = chosen.get("point");
    if (!(point instanceof List) || ((List<Object>) point).size() < 2) {
      return null;
    }
    List<Object> coords = (List<Object>) point;
    double x = ((Number) coords.get(0)).doubleValue();
    double y = ((Number) coords.get(1)).doubleValue();
    try {
      // 关键:真实鼠标事件。JS 派发对这类按钮无效
      inst.page.mouse().click(x, y);
      inst.page.waitForTimeout(400);
    } catch (PlaywrightException e) {
      return Kv.by("label", chosen.getStr("label")).set("point", point)
          .set("error", briefMessage(e.getMessage()));
    }
    return Kv.by("label", chosen.getStr("label")).set("point", point).set("via", "mouse");
  }

  /**
   * 默认点哪个按钮:先右上角 ×,再「取消/关闭/知道了/我接受」这类**非提交**按钮
   *
   * <p>
   * 刻意把「确定/提交」排在最后:关弹窗的命令不该顺手把「删除」「提交」按下去。
   */
  @SuppressWarnings("unchecked")
  private static Kv defaultModalButton(Kv modal, List<Kv> points) {
    Object closePoint = modal.get("closePoint");
    if (closePoint instanceof List && ((List<Object>) closePoint).size() >= 2) {
      return Kv.by("label", "关闭按钮(×)").set("point", closePoint);
    }
    List<String> preferred = List.of("取消", "关闭", "知道了", "我接受", "取 消", "关 闭", "确定", "确 定");
    for (String name : preferred) {
      String wanted = name.replaceAll("\\s+", "");
      for (Kv entry : points) {
        if (wanted.equals(String.valueOf(entry.getStr("label")).replaceAll("\\s+", ""))) {
          return entry;
        }
      }
    }
    return null;
  }

  public RespBodyVo getConsoleLogs(Long browserId, String level, Integer limit) {
    return getConsoleLogs(browserId, level, limit, null);
  }

  /**
   * 按页签过滤控制台日志
   *
   * <p>
   * 多页签任务的日志混在一个列表里,采集时每条行尾已带 {@code @tab <url最后一段>}(见
   * {@link #tabLabel})。{@code tab} 给了就只回匹配的行(all/空 = 不过滤),跨页签流程
   * (如弹窗里的 rtcCall)不用先 switch_tab 再查 —— 以前 get_console_logs 只能查到「当前
   * 切换页签」的错误印象就是这么来的。
   */
  public RespBodyVo getConsoleLogs(Long browserId, String level, Integer limit, String tab) {
    return withInstance(browserId, inst -> {
      java.util.function.Predicate<String> tabMatch = line -> true;
      if (tab != null && !tab.isBlank() && !"all".equalsIgnoreCase(tab)) {
        String marker = "@tab " + tab.trim();
        tabMatch = line -> line.contains(marker);
      }
      List<String> logs = newestLogs(inst.consoleLogs, level, limit, tabMatch);
      List<String> errors = newestLogs(inst.pageErrors, null, limit, tabMatch);
      Kv data = Kv.by("logs", logs).set("errors", errors).set("total", inst.consoleLogs.size());
      if (tab != null && !tab.isBlank() && !"all".equalsIgnoreCase(tab)) {
        data.set("tabFilter", tab.trim());
      }
      return RespBodyVo.ok(data);
    });
  }

  /** Console lines are stored as "type: text", so a level filter is a prefix match. */
  private static List<String> newestLogs(List<String> source, String level, Integer limit) {
    return newestLogs(source, level, limit, line -> true);
  }

  private static List<String> newestLogs(List<String> source, String level, Integer limit,
      java.util.function.Predicate<String> extra) {
    List<String> matched = new ArrayList<>();
    synchronized (source) {
      for (String line : source) {
        if ((level == null || level.isBlank() || line.startsWith(level + ":")) && extra.test(line)) {
          matched.add(line);
        }
      }
    }
    if (limit != null && limit > 0 && matched.size() > limit) {
      return new ArrayList<>(matched.subList(matched.size() - limit, matched.size()));
    }
    return matched;
  }

  private static final String PAGE_HEALTH_PROBE = """
      () => {
        const main = document.querySelector('main,[role="main"]');
        const body = document.body;
        return {
          readyState: document.readyState,
          title: document.title,
          hasMain: !!main,
          mainTextLength: main ? (main.innerText || '').trim().length : -1,
          bodyTextLength: body ? (body.innerText || '').trim().length : 0
        };
      }
      """;

  /**
   * Answers "why did this page not render" in one call.
   *
   * <p>Requests are recorded from the moment a tab is claimed. When the recorder starts lazily here, earlier
   * failures are gone, so the response says to reload and read again rather than implying that nothing failed.
   */
  public RespBodyVo getPageDiagnostics(Long browserId, Integer limit) {
    return withInstance(browserId, inst -> {
      int cap = limit == null || limit <= 0 ? 30 : limit;
      boolean alreadyRecording = inst.recorderAttached;
      boolean recording = ensureRequestRecorder(inst);
      pumpEvents(inst);
      List<Kv> failed = new ArrayList<>();
      List<Kv> httpErrors = new ArrayList<>();
      for (Kv entry : new ArrayList<>(inst.requests)) {
        Object failure = entry.get("failure");
        int status = asInt(entry.get("status"));
        if (failure != null || status >= 400) {
          Kv row = Kv.by("url", truncate(String.valueOf(entry.get("url")), 300)).set("method", entry.get("method"))
              .set("resourceType", entry.get("resourceType"));
          if (failure != null) {
            failed.add(row.set("failure", failure));
          } else {
            httpErrors.add(row.set("status", status));
          }
        }
      }
      List<String> consoleErrors = shortened(newestLogs(inst.consoleLogs, "error", cap));
      List<String> cspViolations = new ArrayList<>();
      synchronized (inst.consoleLogs) {
        for (String line : inst.consoleLogs) {
          if (line.contains("Content Security Policy")) {
            cspViolations.add(truncate(line, DIAGNOSTIC_LINE_CHARS));
          }
        }
      }
      Kv data = Kv.by("url", safeUrl(inst.page)).set("failedRequests", newestRows(failed, cap))
          .set("failedRequestCount", failed.size()).set("httpErrors", newestRows(httpErrors, cap))
          .set("httpErrorCount", httpErrors.size()).set("consoleErrors", consoleErrors)
          .set("pageErrors", shortened(newestLogs(inst.pageErrors, null, cap))).set("cspViolations", newestRows(cspViolations, cap))
          .set("recordedSince", inst.recorderAttachedAt);
      List<String> findings = new ArrayList<>();
      try {
        Object health = inst.page.evaluate(PAGE_HEALTH_PROBE);
        data.set("page", health);
        if (health instanceof Map<?, ?> values && asInt(values.get("mainTextLength")) == 0) {
          findings.add("主内容区是空的：页面框架加载了，但内容没有渲染。");
        }
      } catch (PlaywrightException e) {
        data.set("pageProbeError", briefMessage(e.getMessage()));
      }
      if (!failed.isEmpty()) {
        findings.add(failed.size() + " 个请求在网络层失败，通常是被拦截、代理或地址不通。");
      }
      if (!httpErrors.isEmpty()) {
        findings.add(httpErrors.size() + " 个请求返回 HTTP 4xx/5xx。");
      }
      if (!cspViolations.isEmpty()) {
        findings.add(cspViolations.size() + " 条 CSP 拦截记录。");
      }
      if (!recording) {
        findings.add("这个任务关闭了网络记录，读不到请求数据。");
      } else if (!alreadyRecording) {
        findings.add("网络记录刚刚开启，更早的失败没有记到：reload 后再读一次。");
      }
      if (findings.isEmpty()) {
        findings.add("没有发现失败的请求或错误。");
      }
      return RespBodyVo.ok(data.set("findings", findings));
    });
  }

  /** Diagnostics are read for their cause; get_console_logs still has the longer text. */
  private static final int DIAGNOSTIC_LINE_CHARS = 500;

  private static List<String> shortened(List<String> lines) {
    List<String> result = new ArrayList<>(lines.size());
    for (String line : lines) {
      result.add(truncate(line, DIAGNOSTIC_LINE_CHARS));
    }
    return result;
  }

  private static <T> List<T> newestRows(List<T> rows, int cap) {
    return rows.size() <= cap ? rows : new ArrayList<>(rows.subList(rows.size() - cap, rows.size()));
  }

  public RespBodyVo getConsoleLogs(Long browserId) {
    return withInstance(browserId, inst -> {
      return RespBodyVo
          .ok(Kv.by("logs", new ArrayList<>(inst.consoleLogs)).set("errors", new ArrayList<>(inst.pageErrors)));
    });
  }

  public RespBodyVo clearConsoleLogs(Long browserId) {
    return withInstance(browserId, inst -> {
      inst.consoleLogs.clear();
      inst.pageErrors.clear();
      return RespBodyVo.ok();
    });
  }

  // ==================== 网络 ====================

  /**
   * action 取 abort(拦截)或 mock(返回自定义响应)
   *
   * <p>
   * 规则挂在**这个任务的页签**上(而不是共用的上下文上):共用用户 profile 之后所有任务在同一个
   * 浏览器里,挂上下文会让别的任务也被拦。弹窗、new_tab 出来的新页签会自动补上已有规则,
   * 见 {@link #applyRoutes(BrowserInstance, Page)}。
   */
  public RespBodyVo route(Long browserId, String urlPattern, String action, String body, Integer status,
      String contentType) {
    return withInstance(browserId, inst -> {
      Kv rule = Kv.by("action", action == null || action.isEmpty() ? "abort" : action);
      rule.set("body", body);
      rule.set("status", status == null ? 200 : status);
      rule.set("contentType", contentType == null ? "application/json" : contentType);
      inst.routes.put(urlPattern, rule);

      if (inst.routedPatterns.add(urlPattern)) {
        for (Page page : pagesOf(inst)) {
          registerRoute(inst, page, urlPattern);
        }
      }
      return RespBodyVo.ok(Kv.by("urlPattern", urlPattern).set("action", rule.getStr("action")));
    });
  }

  public RespBodyVo unroute(Long browserId, String urlPattern) {
    return withInstance(browserId, inst -> {
      if (urlPattern == null || urlPattern.isEmpty()) {
        for (Page page : pagesOf(inst)) {
          page.unrouteAll();
        }
        inst.routes.clear();
        inst.routedPatterns.clear();
      } else {
        inst.routes.remove(urlPattern);
        if (inst.routedPatterns.remove(urlPattern)) {
          for (Page page : pagesOf(inst)) {
            page.unroute(urlPattern);
          }
        }
      }
      return RespBodyVo.ok();
    });
  }

  public RespBodyVo getRequests(Long browserId, String filter) {
    return getRequests(browserId, filter, null, null, null);
  }

  /**
   * 读这个任务页签上记录到的请求
   *
   * <p>
   * <b>为什么以前会「什么都读不到」</b>:记录是挂在**页签**上的,而且是从页签被这个任务认领那一刻
   * 才开始记。所以「页面在 start 之前就加载完的请求」「发生在另一个页签里的请求」都不在这里,
   * 空结果并不代表记录坏了。现在回执里带上 {@code recordedSince}(从什么时候开始记)、{@code inflight}
   * (此刻还有几个在途请求)与一句 {@code note},空的时候一眼能看出是哪种情况。
   *
   * @param filter       按 URL 子串过滤
   * @param resourceType 按类型过滤(document/xhr/fetch/script/image…),可选
   * @param limit        最多返回多少条(取**最新**的 N 条),可选
   * @param since        只返回这个时间戳(毫秒)之后发起的请求,可选
   */
  public RespBodyVo getRequests(Long browserId, String filter, String resourceType, Integer limit, Long since) {
    return getRequests(browserId, filter, false, resourceType, limit, since);
  }

  /** Same as above; {@code failedOnly} keeps network failures and HTTP 4xx/5xx responses. */
  public RespBodyVo getRequests(Long browserId, String filter, boolean failedOnly, String resourceType, Integer limit,
      Long since) {
    return withInstance(browserId, inst -> {
      if (!ensureRequestRecorder(inst)) {
        return RespBodyVo.ok(Kv.by("requests", new ArrayList<>()).set("count", 0).set("total", 0)
            .set(networkRecordingOffNote()));
      }
      List<Kv> matched = filterRequests(inst, filter, resourceType, since);
      if (failedOnly) {
        matched.removeIf(entry -> entry.get("failure") == null && asInt(entry.get("status")) < 400);
      }
      if (limit != null && limit > 0 && matched.size() > limit) {
        matched = new ArrayList<>(matched.subList(matched.size() - limit, matched.size()));
      }
      Kv data = Kv.by("requests", matched).set("count", matched.size()).set("total", inst.requests.size())
          .set("recordedSince", inst.recorderAttachedAt).set("inflight", inst.inflight.get())
          .set("filter", filter).set("resourceType", resourceType);
      if (matched.isEmpty()) {
        data.set("note", inst.recorderAttachedAt == 0
            ? "这个任务还没有认领页签,所以什么都没记到"
            : "没有匹配的请求。记录挂在页签上、且从认领那一刻开始:页面在 start 之前发出的请求、"
                + "以及发生在别的页签里的请求都不会出现在这里。先做一次动作(导航/点击)再读,"
                + "或检查 filter/resourceType 是否把结果过滤掉了");
      }
      return RespBodyVo.ok(data);
    });
  }

  /** 按 URL 子串/类型/时间过滤请求记录(最多 200 条),都不传时返回全部 */
  private static List<Kv> filterRequests(BrowserInstance inst, String filter) {
    return filterRequests(inst, filter, null, null);
  }

  private static List<Kv> filterRequests(BrowserInstance inst, String filter, String resourceType, Long since) {
    List<Kv> all = new ArrayList<>(inst.requests);
    List<Kv> matched = new ArrayList<>();
    for (Kv kv : all) {
      if (filter != null && !filter.isEmpty()) {
        String url = kv.getStr("url");
        if (url == null || !url.contains(filter)) {
          continue;
        }
      }
      if (resourceType != null && !resourceType.isEmpty()) {
        String type = kv.getStr("resourceType");
        if (type == null || !type.equalsIgnoreCase(resourceType)) {
          continue;
        }
      }
      if (since != null) {
        Object at = kv.get("requestedAt");
        if (at instanceof Number && ((Number) at).longValue() < since) {
          continue;
        }
      }
      matched.add(kv);
    }
    return matched;
  }

  /**
   * 回看最近一个匹配的响应体
   *
   * <p>
   * 保留最近 100 个响应,filter 按 URL 子串过滤(不传取最近一个)。响应体已经被释放 (例如中间发生过跳转)时,data.bodyError
   * 里会说明原因。
   */
  public RespBodyVo getResponseBody(Long browserId, String filter, Integer index, Integer maxChars) {
    return getResponseBody(browserId, filter, index, maxChars, null);
  }

  public RespBodyVo getResponseBody(Long browserId, String filter, Integer index, Integer maxChars, String requestId) {
    return withInstance(browserId, inst -> {
      if (!ensureRequestRecorder(inst)) {
        RespBodyVo off = RespBodyVo.fail("get_response_body 不可用：网络记录已被配置关掉");
        off.setData(networkRecordingOffNote());
        return off;
      }
      List<BrowserInstance.RecordedResponse> matched = new ArrayList<>();
      for (BrowserInstance.RecordedResponse recorded : snapshotResponses(inst)) {
        if ((filter == null || filter.isEmpty() || recorded.response.url().contains(filter))
            && (requestId == null || requestId.equals(recorded.request.getStr("requestId")))) {
          matched.add(recorded);
        }
      }
      if (matched.isEmpty()) {
        return RespBodyVo.fail(noResponseMatchMessage(inst, filter, requestId));
      }
      int position = index == null ? matched.size() - 1 : index;
      if (position < 0 || position >= matched.size()) {
        return RespBodyVo.fail("get_response_body 索引越界: " + position + ",匹配到 " + matched.size() + " 个响应");
      }
      return RespBodyVo.ok(responseInfo(matched.get(position), maxChars));
    });
  }

  private static List<BrowserInstance.RecordedResponse> snapshotResponses(BrowserInstance inst) {
    synchronized (inst.recentResponses) {
      return new ArrayList<>(inst.recentResponses);
    }
  }

  /**
   * 一条响应都没匹配上时,把「为什么没匹配上」说清楚
   *
   * <p>
   * 实测踩过:调用方拿着 {@code get_requests} 回执里的 {@code requestId} 去 {@code get_response_body},
   * 只拿到「没有匹配的响应: null」—— 那个 {@code null} 是 {@code filter}(它压根没传),而传进去的
   * {@code requestId} 一个字都没出现在错误里。于是三种完全不同的情况(这个 id 不存在 / 它还没收到响应 /
   * 它的响应已经被挤出最近 100 条)在调用方看来一模一样,只能靠反复试。
   *
   * <p>
   * 现在按请求记录回查这个 {@code requestId},分别给出结论。
   */
  private static String noResponseMatchMessage(BrowserInstance inst, String filter, String requestId) {
    StringBuilder text = new StringBuilder("get_response_body 没有匹配的响应: filter=")
        .append(filter == null || filter.isEmpty() ? "(未传)" : filter);
    if (requestId == null || requestId.isEmpty()) {
      return text.append("(响应最多保留最近 100 条)").toString();
    }
    text.append(", requestId=").append(requestId);
    Kv recorded = null;
    synchronized (inst.requests) {
      for (Kv kv : inst.requests) {
        if (requestId.equals(kv.getStr("requestId"))) {
          recorded = kv;
          break;
        }
      }
    }
    if (recorded == null) {
      text.append(":这个 requestId 不在请求记录里(记录挂在页签上、从认领那一刻开始,最多 200 条),"
          + "确认它来自同一个任务、且还没有被挤出记录;也可以只用 filter/index 回看最近 100 条响应");
    } else if (recorded.get("status") == null && recorded.get("failure") == null) {
      text.append(":这条请求还没有收到响应(get_requests 里它的 status 是 null),稍后再读,"
          + "或用 wait_for_response 等一个新响应");
    } else {
      text.append(":这条请求有响应,但响应体已经不在最近 100 条里了(被后面的流量挤出去了),"
          + "回看时去掉 requestId、用 filter 或 index 取;要长期留证据请在动作发生的当下就读它");
    }
    return text.toString();
  }

  /**
   * 等一个网络响应并返回它的响应体
   *
   * <p>
   * SPA 页面的数据都在 XHR 里,而 get_requests 只有 url 和状态码,看不到返回内容。这个接口 等
   * urlPattern(Playwright 通配,如 `**&#47;api&#47;nsrxx&#47;query`)匹配的响应出现,然后直接把
   * 响应体给出来 —— 「点一下 → 等接口 → 读 JSON」一次调用完成。
   *
   * <p>
   * **先回看再等**:`lookBackSeconds`(默认 10 秒)内已经收到过的匹配响应会直接返回,并把 `data.ageMs`
   * 设成它距今的毫秒数。这样在批量里「点击 → wait_for_response」的顺序写法也能
   * 命中(响应往往在点击返回前就到了),不必并发对同一个实例发请求。
   *
   * <p>
   * `lookBackSeconds=0` 表示只等新响应。要看已经发生过的响应,用 get_response_body。
   */
  public RespBodyVo waitForResponse(Long browserId, String urlPattern, Double timeoutSeconds, Integer maxChars,
      Integer lookBackSeconds) {
    return withInstance(browserId, inst -> {
      if (!ensureRequestRecorder(inst)) {
        RespBodyVo off = RespBodyVo.fail("wait_for_response 不可用：网络记录已被配置关掉");
        off.setData(networkRecordingOffNote());
        return off;
      }
      int lookBack = lookBackSeconds == null ? DEFAULT_RESPONSE_LOOKBACK_SECONDS : lookBackSeconds;
      if (lookBack > 0) {
        long earliest = System.currentTimeMillis() - lookBack * 1_000L;
        BrowserInstance.RecordedResponse hit = null;
        for (BrowserInstance.RecordedResponse recorded : snapshotResponses(inst)) {
          if (recorded.at >= earliest && urlMatches(recorded.response.url(), urlPattern)) {
            hit = recorded;
          }
        }
        if (hit != null) {
          Kv kv = responseInfo(hit, maxChars);
          kv.set("ageMs", System.currentTimeMillis() - hit.at).set("fromLookBack", true);
          return RespBodyVo.ok(kv);
        }
      }
      Response response;
      try {
        // 用谓词而不是字符串重载:回看和等待共用同一套匹配,避免"回看命中但等待等不到"
        response = inst.page.waitForResponse(candidate -> urlMatches(candidate.url(), urlPattern),
            new Page.WaitForResponseOptions().setTimeout(timeoutMillis(timeoutSeconds)), () -> {
            });
      } catch (PlaywrightException e) {
        return RespBodyVo.fail(waitFailure("wait_for_response", e));
      }
      BrowserInstance.RecordedResponse recorded = snapshotResponses(inst).stream()
          .filter(item -> item.response == response).findFirst()
          .orElseGet(() -> recordResponse(inst, response));
      Kv kv = responseInfo(recorded, maxChars);
      kv.set("ageMs", 0).set("fromLookBack", false);
      return RespBodyVo.ok(kv);
    });
  }

  /**
   * url 是否匹配 pattern:先按子串,再按通配
   *
   * <p>
   * 通配里的 `*` 可以跨 `/`(即 `**&#47;example.com*` 能匹配 `https://example.com/`)。 这一点比
   * Playwright 原生的通配宽松:原生把 `*` 当成"不含 / 的一串",`https://example.com/` 末尾那个 `/` 会让
   * `**&#47;example.com*` 匹配不上。回看和等待用同一套匹配,行为一致。
   */
  private static boolean urlMatches(String url, String pattern) {
    if (pattern == null || pattern.isEmpty()) {
      return true;
    }
    if (url.contains(pattern)) {
      return true;
    }
    try {
      String regex = globToRegex(pattern);
      if (url.matches(regex)) {
        return true;
      }
      // 模式没写尾部通配时,允许 URL 后面还有内容:实测页签 URL 常带 #fragment 或 ?query,
      // 写 **/smoke.html 却匹配不上 file:///.../smoke.html# 会很费解。
      return url.matches(regex + ".*");
    } catch (PatternSyntaxException e) {
      return false;
    }
  }

  /** 把通配转成正则:`*` 与 `**` 都表示任意字符(可跨 `/`),其余正则元字符按字面处理 */
  private static String globToRegex(String glob) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < glob.length(); i++) {
      char c = glob.charAt(i);
      if (c == '*') {
        sb.append(".*");
        if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
          i++;
        }
      } else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) {
        sb.append('\\').append(c);
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  private static Kv responseInfo(BrowserInstance.RecordedResponse recorded, Integer maxChars) {
    // 先读「收到响应时当场抄下来的」那份:浏览器的响应体早就释放了,惰性读会得到
    // "No resource with given identifier found"(实测 7 秒前的 XHR 就已经读不到)
    Kv kv = recorded.body != null ? cachedBodyInfo(recorded, maxChars) : responseInfo(recorded.response, maxChars);
    if (recorded.body == null && recorded.bodyCaptureError != null
        && !Boolean.TRUE.equals(kv.get("bodyAvailable"))) {
      kv.set("bodyError", recorded.bodyCaptureError).set("bodyAvailable", false);
    }
    kv.set("requestId", recorded.request.get("requestId")).set("request", recorded.request)
        .set("correlationMissed", recorded.request.get("correlationMissed"))
        .set("correlatedBy", recorded.request.get("correlatedBy"))
        .set("respondedAt", recorded.at).set("ageMs", Math.max(0, System.currentTimeMillis() - recorded.at));
    if (recorded.body != null) {
      kv.set("bodyFromCache", true).set("bodyCapturedAt", recorded.bodyAt);
    } else if (!recorded.bodyCaptured && ResponseBodyCache.cacheable(recorded.request.getStr("resourceType"))) {
      kv.set("bodyFromCache", false).set("bodyCapturePending", true);
    }
    return kv;
  }

  /** 用当场抄下来的响应体拼回执,字段与原惰性读法保持一致 */
  private static Kv cachedBodyInfo(BrowserInstance.RecordedResponse recorded, Integer maxChars) {
    int limit = maxChars == null || maxChars <= 0 ? DEFAULT_RESPONSE_BODY_CHARS : maxChars;
    String body = recorded.body;
    Kv kv = Kv.by("url", recorded.response.url()).set("status", recorded.response.status());
    kv.set("body", truncate(body, limit));
    kv.set("bodyLength", body.length()).set("truncated", body.length() > limit || recorded.bodyTruncated)
        .set("bodyAvailable", true);
    if (recorded.bodyTruncated) {
      kv.set("bodyCachedChars", ResponseBodyCache.maxChars());
    }
    return kv;
  }

  private static Kv responseInfo(Response response, Integer maxChars) {
    int limit = maxChars == null || maxChars <= 0 ? DEFAULT_RESPONSE_BODY_CHARS : maxChars;
    Kv kv = Kv.by("url", response.url()).set("status", response.status());
    String body = null;
    try {
      body = response.text();
    } catch (PlaywrightException e) {
      kv.set("bodyError", briefMessage(e.getMessage())).set("bodyAvailable", false).set("bodyHint",
          "响应体已经不在浏览器里了:改用 wait_for_response 等一次新响应(它先回看再等,通常一次就能命中)");
    }
    if (body != null) {
      kv.set("body", truncate(body, limit));
      kv.set("bodyLength", body.length()).set("truncated", body.length() > limit).set("bodyAvailable", true);
    }
    return kv;
  }

  // ==================== 页面状态汇总 ====================

  /**
   * 一次拿到「页面现在是什么状态」需要的全部信息
   *
   * <p>
   * 替代 get_url + get_title + get_tabs + get_dialog + get_console_logs +
   * get_requests 六次调用。 不返回 DOM 快照文本(那是 get_browser_state 的活),只做状态汇总。
   *
   * <p>
   * 返回 data.url、data.title、data.tabs、data.dialog(带 seq/timestamp)、data.loading、
   * data.logs /
   * data.errors(includeConsole=true)、data.requests(includeRequests=true)。
   */
  public RespBodyVo getPageSnapshot(Long browserId, Boolean includeConsole, Boolean includeRequests,
      String requestFilter) {
    return withInstance(browserId, inst -> {
      List<TabInfo> infos = tabInfos(inst);
      TabInfo current = currentTab(infos);
      Kv kv = Kv.by("url", inst.page.url()).set("title", current == null ? "" : current.title())
          .set("tabs", tabs(infos))
          .set("dialog", inst.lastDialog).set("loading", isPageLoading(inst));
      if (includeConsole != null && includeConsole) {
        kv.set("logs", new ArrayList<>(inst.consoleLogs));
        kv.set("errors", new ArrayList<>(inst.pageErrors));
      }
      if (includeRequests != null && includeRequests) {
        if (ensureRequestRecorder(inst)) {
          kv.set("requests", filterRequests(inst, requestFilter));
        } else {
          kv.set("requests", new ArrayList<>());
          kv.set(networkRecordingOffNote());
        }
      }
      return RespBodyVo.ok(kv);
    });
  }

  /** 页面是否还在加载(document.readyState !== 'complete') */
  private static boolean isPageLoading(BrowserInstance inst) {
    try {
      Object state = inst.page.evaluate("() => document.readyState");
      return state != null && !"complete".equals(String.valueOf(state));
    } catch (PlaywrightException e) {
      return false;
    }
  }

  // ==================== 快照差异与元素定位信息 ====================

  /**
   * 与上一次快照比较,返回新增/消失的行
   *
   * <p>
   * 会重新执行一次 buildDomTree(和 get_browser_state 一样),再和上一次的文本按行做多重集差集。
   * 判断「刚才那一下到底有没有让页面变化」比重新读整页省 token:data.changed=false 就说明 快照内容一模一样。
   *
   * <p>
   * 返回 data.changed、data.first(第一次快照没有可比对象)、data.added、data.removed、
   * data.url、data.title、data.tabs;added/removed 各最多 200 行。
   */
  public RespBodyVo diffDomText(Long browserId, Boolean highlight, Integer viewportExpansion) {
    return withInstance(browserId, inst -> {
      String previous = inst.lastDomText;
      RespBodyVo current = buildState(inst, highlight, viewportExpansion);
      if (!current.isOk() || !(current.getData() instanceof Kv)) {
        return current;
      }
      Kv data = (Kv) current.getData();
      String text = data.getStr("text");
      Kv diff = Kv.by("url", data.get("url")).set("title", data.get("title")).set("tabs", data.get("tabs"));
      if (previous == null) {
        diff.set("first", true).set("changed", true).set("added", firstLines(text)).set("removed", new ArrayList<>());
        return RespBodyVo.ok(diff);
      }
      Map<String, Integer> before = countLines(previous);
      Map<String, Integer> after = countLines(text);
      List<String> added = new ArrayList<>();
      List<String> removed = new ArrayList<>();
      for (Map.Entry<String, Integer> entry : after.entrySet()) {
        int delta = entry.getValue() - before.getOrDefault(entry.getKey(), 0);
        for (int i = 0; i < delta && added.size() < maxDiffLines(); i++) {
          added.add(entry.getKey());
        }
      }
      for (Map.Entry<String, Integer> entry : before.entrySet()) {
        int delta = entry.getValue() - after.getOrDefault(entry.getKey(), 0);
        for (int i = 0; i < delta && removed.size() < maxDiffLines(); i++) {
          removed.add(entry.getKey());
        }
      }
      diff.set("first", false).set("changed", !added.isEmpty() || !removed.isEmpty());
      diff.set("added", added).set("removed", removed);
      return RespBodyVo.ok(diff);
    });
  }

  private static Map<String, Integer> countLines(String text) {
    Map<String, Integer> counts = new LinkedHashMap<>();
    if (text == null) {
      return counts;
    }
    for (String line : text.split("\n")) {
      counts.merge(line, 1, Integer::sum);
    }
    return counts;
  }

  private static List<String> firstLines(String text) {
    List<String> lines = new ArrayList<>();
    if (text == null) {
      return lines;
    }
    for (String line : text.split("\n")) {
      if (lines.size() >= maxDiffLines()) {
        break;
      }
      lines.add(line);
    }
    return lines;
  }

  /**
   * 返回「索引 → 元素定位信息」的映射
   *
   * <p>
   * 快照文本里只有语义属性,没有 id/class/href,想拿这些以前只能上 execute_js。这个接口按 当前快照的 xpath
   * 一次回查所有元素,给出 index、tag、xpath、id、className、href、name、text。
   *
   * <p>
   * 索引仍然来自最近一次 get_browser_state;没有快照时直接报错。
   */
  public RespBodyVo getInteractiveMap(Long browserId) {
    return getInteractiveMap(browserId, null);
  }

  public RespBodyVo getInteractiveMap(Long browserId, String filter) {
    return withInstance(browserId, inst -> {
      if (inst.domState == null) {
        // 以前这里直接失败,要求调用方「先调 get_browser_state」——多一次往返,而且很容易漏。
        // 索引本来就是本命令的产物,自己建一次快照即可(不落盘,不产生截图/文本垃圾文件)。
        RespBodyVo built = buildState(inst, false, 0);
        if (!built.isOk()) {
          return built;
        }
      }
      List<Kv> items = interactiveElements(inst);
      int total = items.size();
      List<Kv> filtered = filterElements(items, filter);
      return RespBodyVo.ok(Kv.by("count", filtered.size()).set("total", total)
          .set("filter", filter == null || filter.isBlank() ? null : filter)
          .set("elements", filtered)
          .set("source", "get_browser_state 快照(索引与 click_element_by_index / input_text / "
              + "check_element_by_index 等按索引命令共用)"));
    });
  }

  /**
   * 按子串过滤元素清单(不区分大小写,作用于多个常用字段)
   *
   * <p>
   * 长页面上 get_interactive_map 会返回几百个元素,调用方往往只要某一类图标或某个文本的 index/rect。
   * 这里对 {@code iconHref}、{@code iconLabel}、{@code text}、{@code id}、{@code className}、{@code xpath}
   * 做子串匹配,空/空白过滤条件返回原清单。索引原样保留,过滤结果可直接喂给按索引命令。
   */
  private static List<Kv> filterElements(List<Kv> items, String filter) {
    if (filter == null || filter.isBlank()) {
      return items;
    }
    String needle = filter.toLowerCase();
    List<Kv> out = new ArrayList<>();
    for (Kv item : items) {
      for (String key : new String[] {"iconHref", "iconLabel", "text", "id", "className", "xpath"}) {
        Object value = item.get(key);
        if (value != null && value.toString().toLowerCase().contains(needle)) {
          out.add(item);
          break;
        }
      }
    }
    return out;
  }

  /**
   * 当前快照里的可交互元素清单
   *
   * <p>
   * 索引型命令(click_element_by_index、input_text、check_element_by_index、get_element_text …)靠的就是
   * 这份清单里的 {@code index};以前只有 {@code get_interactive_map} 能拿到它,而 {@code get_browser_state}
   * 只回一棵文本树,调用方很容易以为索引 API 不可用(实测踩过:整场任务全部退回手写 execute_js)。
   */
  private static List<Kv> interactiveElements(BrowserInstance inst) {
    DOMState state = inst.domState;
    List<Kv> items = new ArrayList<>();
    if (state == null || state.getSelectorMap() == null) {
      return items;
    }
    List<Integer> indices = new ArrayList<>(state.getSelectorMap().keySet());
    indices.sort(null);

    // 一批 xpath 一次求值(每个元素一次 evaluate 会把往返数乘以元素数)。带 frame 的快照必须**按 frame 分组**:
    // xpath 只能在它自己的文档里求值,在主文档里 document.evaluate 找不到 iframe 内部的节点
    Map<Integer, List<Integer>> byFrame = new LinkedHashMap<>();
    for (Integer index : indices) {
      FrameSnapshot snapshot = state.frameOf(index);
      int ordinal = snapshot == null ? -1 : snapshot.index;
      byFrame.computeIfAbsent(ordinal, key -> new ArrayList<>()).add(index);
    }

    Map<Integer, Object> resolved = new LinkedHashMap<>();
    // 逐 frame 的求值失败原因:以前这里直接 continue,索引全变成 resolved:false,
    // 回执只说「页面在读取期间变化或部分读取失败」—— 而**真正的原因(异常文本)被丢掉了**,
    // 那恰好是排查时最需要的东西(到底是 frame 被拆了、还在导航中、还是别的)。
    Map<Integer, String> resolveErrors = new LinkedHashMap<>();
    for (Map.Entry<Integer, List<Integer>> group : byFrame.entrySet()) {
      List<Integer> groupIndices = group.getValue();
      List<String> xpaths = new ArrayList<>(groupIndices.size());
      for (Integer index : groupIndices) {
        DOMElementNode node = state.getSelectorMap().get(index);
      xpaths.add("/" + (node == null ? "" : node.getXpath()));
      }
      Frame root = null;
      if (group.getKey() != null && group.getKey() >= 0) {
        FrameSnapshot snapshot = state.getFrames().get(group.getKey());
        root = findFrameByUrl(inst, snapshot.url, snapshot.name);
        if (root == null && snapshot.frame != null && !snapshot.frame.isDetached()) {
          root = snapshot.frame;
        }
      }
      Object raw;
      try {
        raw = (root == null ? inst.page.mainFrame() : root).evaluate(ELEMENTS_PROBE, xpaths);
      } catch (PlaywrightException e) {
        String reason = briefMessage(e.getMessage());
        for (Integer index : groupIndices) {
          resolveErrors.put(index, reason);
        }
        continue;
      }
    List<?> list = raw instanceof List ? (List<?>) raw : new ArrayList<>();
      for (int i = 0; i < groupIndices.size(); i++) {
        resolved.put(groupIndices.get(i), i < list.size() ? list.get(i) : null);
      }
    }

    for (Integer index : indices) {
      DOMElementNode node = state.getSelectorMap().get(index);
      Kv item = Kv.by("index", index);
      Object entry = resolved.get(index);
      if (entry instanceof Map) {
        item.set((Map<?, ?>) entry);
      }
      item.set("resolved", entry instanceof Map);
      if (!(entry instanceof Map) && resolveErrors.containsKey(index)) {
        // 把「为什么这个索引没解析出来」带上:调用方据此判断该等页面回来、还是该重新取快照
        item.set("resolveError", resolveErrors.get(index));
      }
      if (node != null) {
        item.set("xpath", node.getXpath());
        // 快照侧的身份要另存一份:上面 item.set((Map) entry) 已经把 tag/id/name 覆盖成**重读**回来的值,
        // 原值不留档就没法回答「这个位置还是不是当初那个元素」(snapshotIssues 的逐元素重校验要用)。
        item.set("snapshotTag", node.getTagName());
        Map<String, String> snapshotAttrs = node.getAttributes();
        if (snapshotAttrs != null) {
          if (snapshotAttrs.get("id") != null) {
            item.set("snapshotId", snapshotAttrs.get("id"));
          }
          if (snapshotAttrs.get("name") != null) {
            item.set("snapshotName", snapshotAttrs.get("name"));
          }
        }
        if (!(entry instanceof Map)) {
          item.set("tag", node.getTagName()).set("text", "[element could not be re-read]");
        }
      }
      FrameSnapshot snapshot = state.frameOf(index);
      if (snapshot != null) {
        item.set("frameIndex", snapshot.index).set("frameUrl", snapshot.url);
      }
      items.add(item);
    }
    return items;
  }

  /**
   * 一次回查一批元素的属性 + 监听器情况
   *
   * <p>
   * 顺手把「这个元素有没有挂事件监听器」带上(见 {@link ListenerProbe#probe}):成本只是一次 evaluate 里的几行
   * 属性检查,却能让「哪些元素是死的」一眼可见 —— 实测最贵的那个坑(upload_file 报成功、页面没生效)就卡在
   * 「这个 input 根本没人监听」上,而当时只能靠手写 execute_js 一点点摸。
   */
  private static final String ELEMENTS_PROBE = "(list) => {"
      + " const probe = " + ListenerProbe.FRAMEWORK_TRACES + ";"
      + " return list.map(xpath => {"
      + " const r = document.evaluate(xpath, document, null, XPathResult.FIRST_ORDERED_NODE_TYPE, null);"
      + " const e = r.singleNodeValue; if (!e) return null;"
      + " const rect = e.getBoundingClientRect();"
      + " const info = probe(e);"
      + " const traces = info && info.traces ? info.traces : [];"
      // 图标按钮没有文字,语义全在内层 svg 上:取 <use> 的 href(#图标名)、aria-label、title,
      // 让 click_element_by_text / by_role 能按「电话/视频」这类语义命中纯图标按钮,
      // 不必再手写 execute_js 探 DOM(实测 HuLa 通话入口就是这么找到的)
      + " const inner = e.querySelector ? e.querySelector('use') : null;"
      + " const iconHref = inner ? (inner.getAttribute('href') || inner.getAttribute('xlink:href')) : null;"
      + " const labeled = e.closest ? e.closest('[aria-label]') : null;"
      + " const iconLabel = e.getAttribute('aria-label') || e.getAttribute('title')"
      + "   || (labeled ? labeled.getAttribute('aria-label') : null);"
      + " return { tag: e.tagName, id: e.id || null,"
      + " className: typeof e.className === 'string' ? e.className : null,"
      + " href: e.getAttribute ? e.getAttribute('href') : null,"
      + " iconHref: iconHref || null,"
      + " iconLabel: iconLabel || null,"
      + " name: e.getAttribute ? e.getAttribute('name') : null,"
      + " type: e.getAttribute ? e.getAttribute('type') : null,"
      + " value: (e.value === undefined ? null : String(e.value).slice(0, 120)),"
      + " checked: (e.checked === undefined ? null : !!e.checked),"
      // 批量路径上不能对每个元素都开一次 CDP 会话,所以只能说「有痕迹」或「未知」——
      // 绝不把「没探到」写成 false(那是假阴性,正是这个坑最危险的地方)
      + " hasListeners: traces.length > 0 ? true : null,"
      + " listeners: traces,"
      + " listenerDetection: 'heuristic',"
      + " visible: rect.width > 0 && rect.height > 0,"
      + " rect: [Math.round(rect.left), Math.round(rect.top), Math.round(rect.width), Math.round(rect.height)],"
      + " text: (e.innerText || '').trim().replace(/\\s+/g, ' ').slice(0, 120) }; }); }";

  // ==================== 读图(OCR) ====================

  /**
   * 用本机 OCR 读图上的文字
   *
   * <p>
   * <b>为什么要有这条命令</b>:有些模型不支持图片输入({@code read_image} 直接报「does not declare image
   * input」),于是「必须看图」的环节(验证码、二维码、公告维护图)全都断了。以前只能靠一句
   * 「用 Windows 自带 OCR」在每个任务 skill 里各写一遍,换个人写就重踩一遍。这里把它固化下来:
   *
   * <ul>
   * <li>{@code path}:直接读服务端上已有的一张图(截图、上传的图样都行);</li>
   * <li>{@code index} / {@code selector}:先在页面上截这个元素,再读它(验证码最常用)。</li>
   * </ul>
   *
   * <p>
   * 走的是 Windows 自带的 {@code Windows.Media.Ocr},不需要装任何东西,也不需要联网。识别中文需要系统装了
   * 对应语言包;没装时会明确说「本机没有可用的 OCR 语言包」并列出已装的语言,而不是给一段乱码。
   *
   * @param path     图片路径(服务端本地路径);与 index/selector 三选一
   * @param index    元素索引
   * @param selector 元素选择器
   * @param frame    元素在跨域 iframe 里时传
   * @param language OCR 语言,默认 {@code zh-Hans-CN}
   */
  public RespBodyVo ocrImage(Long browserId, String path, Integer index, String selector, String frame,
      String language) {
    Path image = null;
    String imageUrl = null;
    String target;
    if (path != null && !path.isBlank()) {
      image = Paths.get(path).toAbsolutePath().normalize();
      target = "path=" + path;
      BrowserInstance inst = INSTANCES.get(browserId);
      if (inst != null) {
        // 落盘在 data/<id>/ 下的图可以直接 GET,贴给用户看
        imageUrl = shotUrl(inst, image.toString());
      }
    } else if (index != null || (selector != null && !selector.isBlank())) {
      BrowserInstance inst = INSTANCES.get(browserId);
      if (inst == null) {
        return notFound(browserId);
      }
      String shotPath = defaultShotPath(inst);
      RespBodyVo shot = elementScreenshot(inst, index, selector, shotPath, Boolean.FALSE, frame);
      if (!shot.isOk()) {
        return shot;
      }
      Kv shotData = shot.getData() instanceof Kv ? (Kv) shot.getData() : new Kv();
      image = shotData.getStr("path") == null ? null : Paths.get(shotData.getStr("path"));
      imageUrl = shotData.getStr("url");
      target = String.valueOf(shotData.get("target"));
    } else {
      return RespBodyVo.fail("ocr_image 需要 path,或 index / selector 之一");
    }
    if (image == null || !Files.isRegularFile(image)) {
      return RespBodyVo.fail("ocr_image 找不到图片：" + image);
    }
    Kv read = OcrEngine.read(image, language);
    Kv data = new Kv();
    data.putAll(read);
    data.set("target", target).set("imagePath", image.toAbsolutePath().toString());
    if (imageUrl != null) {
      data.set("imageUrl", imageUrl);
    }
    if (!Boolean.TRUE.equals(read.get("ok"))) {
      // 只有走系统 OCR 时才谈"这台机器有没有 OCR 能力";外部命令失败要说的是命令本身
      if (OcrEngine.ENGINE_WINDOWS.equals(read.getStr("engine"))) {
        data.set("ocrSupported", WindowsOcr.available());
      }
      data.set("engineHint", OcrEngine.ENGINE_WINDOWS.equals(read.getStr("engine"))
          ? "这次用的是系统 OCR（Windows.Media.Ocr），它擅长短文本、不擅长整页扫描件；"
              + "公告/票据/表格截图这类整页文档建议把 " + OcrEngine.KEY_ENGINE + " 配成 command，"
              + "用 " + OcrEngine.KEY_COMMAND + " 指定一个文档级 OCR 工具"
          : "这次用的是外部命令 OCR（" + OcrEngine.describe() + "）；"
              + "命令没跑通时可先手工执行一次同一条命令,确认工具本身可用");
    }
    return RespBodyVo.ok(data);
  }

  // ==================== 人机协同 ====================

  /**
   * 人工待办的过期时刻
   *
   * <p>
   * 三个参数说的是同一件事,优先级从高到低:{@code expiresAt}(绝对毫秒时间戳)→
   * {@code expiresInSeconds}(相对秒数)→ {@code timeoutSeconds}(相对秒数,历史名字)。都不给时用默认时长。
   *
   * <p>
   * 抽成静态方法是为了能直接对「优先级」写用例。这段逻辑原先埋在方法体里,而它恰好是那次
   * 「参数被静默忽略」事故的责任点:调用方按回执里输出的 {@code expiresInSeconds} 写回参数,
   * 却因为没有这个入参而落到默认值上,待办在人看到之前就过期了。
   */
  static long humanDeadline(long now, Integer timeoutSeconds, Long expiresAt, Integer expiresInSeconds) {
    if (expiresAt != null && expiresAt > 0) {
      return expiresAt;
    }
    int ttl;
    if (expiresInSeconds != null && expiresInSeconds > 0) {
      ttl = expiresInSeconds;
    } else {
      ttl = timeoutSeconds == null || timeoutSeconds <= 0 ? DEFAULT_HUMAN_TIMEOUT_SECONDS : timeoutSeconds;
    }
    return now + ttl * 1_000L;
  }

  /**
   * 发起一个人工介入请求
   *
   * <p>
   * 验证码、短信码、人工登录这类环节,智能体既读不了图也拿不到凭证,只能请人来做。这个接口 把「请人」这件事固定下来:
   *
   * <ol>
   * <li>request_human_input 建一个待办,可选把某个元素(验证码图)截下来落盘,回执给 imagePath/imageUrl
   * (要内联 base64 才传 inline:true),并把当前页签带到最前</li>
   * <li>人看到图和页面后,把答案用 submit_human_input 提交(或者直接在有头浏览器里自己操作完)</li>
   * <li>智能体用 get_human_input 取答案;带 timeoutSeconds 时可以当长轮询用</li>
   * </ol>
   *
   * <p>
   * <b>读不了图的模型怎么办</b>:默认**不**回 {@code imageBase64}(那张图的 base64 动辄几十 KB,落到回执里
   * 基本只会被原样读进上下文,白烧 token,而且多数模型读不了图)。默认给的是 {@code imagePath}(服务端本地路径)
   * 与 {@code imageUrl}(可直接 GET 的地址,能贴给用户);确实要把图喂给视觉模型时才传 {@code inline:true}。
   * 另外在 {@code ocr:true} 时用**本机 OCR**(Windows 自带 {@code Windows.Media.Ocr})把图上的文字一并读出来
   * —— 「验证码是什么」这类问题读不了图的模型也能自己答一部分。
   *
   * @param prompt         要人做什么(不传 steps 时必填)
   * @param index          要截图的元素索引(可选)
   * @param selector       要截图的元素选择器(可选)
   * @param timeoutSeconds 等待时长(秒),默认 300
   * @param steps          一次带多个待办:{@code [{prompt, index?, selector?}, ...]},人一次做完,少几次往返
   * @param expiresAt      绝对过期时刻(毫秒时间戳):二维码这类**有短时效**的场景用它,比 timeoutSeconds 直白,
   *                       并且过期后会明确回 {@code status:"expired"} 而不是让人干等
   * @param expiresInSeconds 相对时长(秒),与 {@code timeoutSeconds} 是同一件事的另一个名字。
   *                       回执里本来就输出 {@code expiresInSeconds},调用方照着回执写回来是最自然的写法,
   *                       所以这里也收下它;两个都给时以它为准。
   * @param ocr            是否用本机 OCR 读图上的文字,默认 false
   * @param ocrLanguage    OCR 语言,默认 {@code zh-Hans-CN}
   * @param inline         是否内联 base64,默认 false:默认只回 imagePath/imageUrl(省上下文,与 screenshot /
   *                       get_element_screenshot 一致);确实要把图喂给视觉模型时才传 true
   */
  public RespBodyVo requestHumanInput(Long browserId, String prompt, Integer index, String selector,
      Integer timeoutSeconds, List<Kv> steps, Long expiresAt, Integer expiresInSeconds, Boolean ocr,
      String ocrLanguage, Boolean inline, String frame) {
    return withInstance(browserId, inst -> {
      if ((prompt == null || prompt.isBlank()) && (steps == null || steps.isEmpty())) {
        return RespBodyVo.fail("request_human_input 需要 prompt,或用 steps 给出待办清单");
      }
      long now = System.currentTimeMillis();
      long deadline = humanDeadline(now, timeoutSeconds, expiresAt, expiresInSeconds);
      String requestId = "hr-" + inst.humanSeq.incrementAndGet() + "-" + SnowflakeIdUtils.id();
      Kv request = Kv.by("requestId", requestId).set("prompt", prompt).set("status", "pending").set("answer", null)
          .set("createdAt", now).set("expiresAt", deadline);
      inst.humanRequests.put(requestId, request);
      // 需要人工介入时把页面带到最前,人才能直接看到验证码/表单
      activate(inst.page);
      Kv data = Kv.by("requestId", requestId).set("prompt", prompt).set("expiresAt", deadline)
          .set("expiresInSeconds", Math.max(0, (deadline - now) / 1000)).set("url", inst.page.url());
      if (deadline <= now) {
        // 过期时刻已经过去了:直接说清楚,别让人等一个永远不会来的答复
        request.set("status", "expired");
        data.set("status", "expired").set("note", "expiresAt 已经过去了,这个请求没有生效;请重新发起");
        return RespBodyVo.ok(data);
      }

      boolean wantOcr = Boolean.TRUE.equals(ocr);
      // 默认**不**内联 base64:一张 120×120 的二维码 PNG 就有几 KB,稍大的验证码图几十 KB,而它落到
      // 回执里基本只有一个下场 —— 被调用方原样读进上下文(几万 token,多数模型还读不了图)。
      // 与 screenshot / get_element_screenshot 的默认保持一致:落盘 + 给 URL,要内联才显式传 inline=true。
      boolean wantInline = Boolean.TRUE.equals(inline);
      // 第一个要看图的目标:老写法(index/selector)或 steps 里第一个带目标的步骤
      Integer shotIndex = index;
      String shotSelector = selector;
      String shotPrompt = prompt;
      // 验证码/二维码经常在跨域 iframe 里(实测企业微信登录页的二维码就在 iframe 中),
      // 不给 frame 时 selector 只在顶层文档找,回执里 imageUrl 会是空的 —— 所以这里一路透传下去
      String shotFrame = frame;
      if (steps != null && !steps.isEmpty()) {
        List<Kv> items = new ArrayList<>();
        int seq = 0;
        for (Kv step : steps) {
          String stepId = "s" + (++seq);
          Kv item = Kv.by("stepId", stepId).set("prompt", step.getStr("prompt")).set("status", "pending")
              .set("answer", null);
          if (step.get("index") != null) {
            item.set("index", step.get("index"));
          }
          if (step.getStr("selector") != null) {
            item.set("selector", step.getStr("selector"));
          }
          if (step.getStr("frame") != null) {
            item.set("frame", step.getStr("frame"));
          }
          items.add(item);
        }
        request.set("steps", items).set("status", "pending");
        data.set("steps", items).set("stepCount", items.size());
        if (shotPrompt == null || shotPrompt.isBlank()) {
          shotPrompt = steps.get(0).getStr("prompt");
        }
        if (shotIndex == null && (shotSelector == null || shotSelector.isBlank())) {
          Object stepIndex = steps.get(0).get("index");
          String stepSelector = steps.get(0).getStr("selector");
          shotIndex = stepIndex instanceof Number ? ((Number) stepIndex).intValue() : null;
          shotSelector = stepSelector;
          if (shotFrame == null || shotFrame.isBlank()) {
            shotFrame = steps.get(0).getStr("frame");
          }
        }
        data.set("note", "这是一次带多步待办的请求:让人一次做完,再用 submit_human_input 按 stepId 逐个回填;"
            + "全部回填后 get_human_input 的 status 会变成 answered");
      }

      if (shotIndex != null || (shotSelector != null && !shotSelector.isEmpty())) {
        // 请人看验证码/二维码是「确实必须看图」的场景:落盘 + 内联 + 可 GET 的 URL 一起给,
        // 读不了图的模型至少还能把 imageUrl 贴给用户,或走 OCR
        String path = defaultShotPath(inst);
        RespBodyVo shot = elementScreenshot(inst, shotIndex, shotSelector, path, wantInline, shotFrame);
        if (shot.isOk() && shot.getData() instanceof Kv) {
          Kv shotData = (Kv) shot.getData();
          if (wantInline) {
            data.set("imageBase64", shotData.getStr("base64"));
          } else {
            // 说清「为什么没有 base64」以及怎么拿到它,免得调用方以为截图失败了
            data.set("base64Omitted", true).set("imageNote",
                "默认不内联 base64(一张验证码/二维码就几十 KB,读进上下文只烧 token):要看图请 GET data.imageUrl,"
                    + "确实需要内联再传 inline=true");
          }
          data.set("imageSize", shotData.get("size"))
              .set("imagePath", shotData.getStr("path"))
              .set("imageUrl", shotData.getStr("url"))
              // 截图取自哪个 frame/选择器:跨域 iframe 里截图时,这是判断「到底截到没有」的唯一线索
              .set("imageTarget", shotData.getStr("target"));
        } else {
          data.set("imageError", shot.getMsg());
        }
      }

      if (wantOcr) {
        String imagePath = data.getStr("imagePath");
        if (imagePath == null || imagePath.isEmpty()) {
          data.set("ocrError", "ocr:true 需要 index / selector(或 steps 里的第一个带目标的步骤)来指定要读的图");
        } else {
          Kv read = WindowsOcr.read(Paths.get(imagePath), ocrLanguage);
          data.set("ocr", read);
          if (Boolean.TRUE.equals(read.get("ok"))) {
            data.set("ocrText", read.getStr("text"));
          } else {
            data.set("ocrError", read.getStr("error"));
          }
        }
      }
      boolean overlayShown = HumanInputOverlay.show(inst, requestId, prompt, deadline, stepList(request));
      data.set("overlayShown", overlayShown);
      data.set("nextStep", overlayShown
          ? "已在页面弹出提示与输入框。请立即使用你自己的用户提问工具（如 AskUserQuestion）或在对话中通知用户并等待回复，不要只调 request_human_input 后空等；用户可在页面浮层提交（通过 get_human_input 读取）或在对话中直接回复。"
          : "请立即使用你自己的用户提问工具（如 AskUserQuestion）或在对话中通知用户并等待回复，不要只调 request_human_input 后空等。");
      return RespBodyVo.ok(data);
    });
  }

  /**
   * 向用户提问,拿一个答复回来
   *
   * <p>
   * 与 {@link #requestHumanInput} 的区别是<b>语义与形态</b>,不是机制:
   *
   * <ul>
   * <li>{@code request_human_input} 说的是「请人到浏览器里做一件事」(扫码、登录、过滑块),可以带一张
   * 元素的截图;</li>
   * <li>{@code ask_user} 说的是「有一个只有人知道的值,请告诉我」——银行卡号、身份证号、验证码、
   * 「这两张卡用哪一张」。它<b>不截图、不抢焦点</b>,但可以带选项让用户挑。</li>
   * </ul>
   *
   * <p>
   * 实测这一类需求出现得非常频繁(换绑手机号要卡号 + 身份证号 + 两个验证码;银行卡验证要选卡),
   * 而当时只能借 {@code request_human_input} 的壳子说「请输入图片验证码」这种话,语义是拧的。
   *
   * <p>
   * <b>参数与答复的形态对齐 agent 侧的同名工具</b>({@code ask_user_question}),这样模型在两边
   * 不必换心智模型:
   *
   * <pre>
   * questions: [{ id, question, header?, options?: [{label, description?}], multiSelect? }]
   * </pre>
   *
   * 答复用 {@code submit_human_input} 的 {@code answers} 按 {@code id} 逐条回填
   * ({@code {"卡号":"6212…"}}),多选可以给数组;全部回填完 {@code status} 才是 {@code answered}。
   * 取答复用 {@code get_human_input},回执里除了逐条的 {@code steps},还会给一份与 agent 侧同形的
   * {@code answers:[{id, selected[], custom?}]}。
   *
   * <p>
   * <b>实现上复用 {@code steps} 那套机制</b>:一个问题就是一步({@code stepId} 就是问题的 {@code id}),
   * 于是「按 id 逐条回填 / 部分回填 / 全部填完才算完成」这些行为都不用再写一遍。
   */
  public RespBodyVo askUser(Long browserId, List<Kv> questions, Integer timeoutSeconds, Long expiresAt,
      Integer expiresInSeconds) {
    return withInstance(browserId, inst -> {
      if (questions == null || questions.isEmpty()) {
        return RespBodyVo.fail("ask_user 需要 questions(至少一个问题,每个问题要有 id 与 question)");
      }
      for (int i = 0; i < questions.size(); i++) {
        Kv question = questions.get(i);
        if (question == null || question.getStr("id") == null || question.getStr("id").isBlank()) {
          return RespBodyVo.fail("ask_user 第 " + (i + 1) + " 个问题缺少 id:答复要按 id 回填,没有 id 就对不上");
        }
        if (question.getStr("question") == null || question.getStr("question").isBlank()) {
          return RespBodyVo.fail("ask_user 第 " + (i + 1) + " 个问题缺少 question");
        }
      }
      long now = System.currentTimeMillis();
      long deadline = humanDeadline(now, timeoutSeconds, expiresAt, expiresInSeconds);
      String requestId = "aq-" + inst.humanSeq.incrementAndGet() + "-" + SnowflakeIdUtils.id();

      List<Kv> steps = new ArrayList<>();
      List<String> ids = new ArrayList<>();
      for (Kv question : questions) {
        String id = question.getStr("id");
        Kv step = Kv.by("stepId", id).set("prompt", question.getStr("question")).set("status", "pending")
            .set("answer", null);
        if (question.get("header") != null) {
          step.set("header", question.get("header"));
        }
        if (question.get("options") != null) {
          step.set("options", question.get("options"));
        }
        if (question.get("multiSelect") != null) {
          step.set("multiSelect", question.get("multiSelect"));
        }
        steps.add(step);
        ids.add(id);
      }

      String prompt = "请回答 " + steps.size() + " 个问题:" + String.join(" / ", ids);
      Kv request = Kv.by("requestId", requestId).set("prompt", prompt).set("status", "pending").set("answer", null)
          .set("createdAt", now).set("expiresAt", deadline).set("kind", "ask_user").set("steps", steps);
      inst.humanRequests.put(requestId, request);

      Kv data = Kv.by("requestId", requestId).set("prompt", prompt).set("expiresAt", deadline)
          .set("expiresInSeconds", Math.max(0, (deadline - now) / 1000)).set("questions", questions)
          .set("questionIds", ids);
      if (deadline <= now) {
        request.set("status", "expired");
        data.set("status", "expired").set("note", "expiresAt 已经过去了,这个提问没有生效;请重新发起");
        return RespBodyVo.ok(data);
      }
      // 与 request_human_input 不同:纯问答**不抢焦点**。人可能正看着别处,而这个问题不要求他去看页面
      return RespBodyVo.ok(data);
    });
  }

  /** 提交人工答复,返回 data.status 与 data.answer */
  public RespBodyVo submitHumanInput(Long browserId, String requestId, String answer) {
    return submitHumanInput(browserId, requestId, answer, null, null);
  }

  /**
   * 同上,支持按 {@code stepId} 逐个回填多步待办
   *
   * @param stepId  只回填某一步;为空时回填整条请求(answers 优先)
   * @param answers {@code {stepId: answer}} 一次回填多步
   */
  public RespBodyVo submitHumanInput(Long browserId, String requestId, String answer, String stepId,
      JSONObject answers) {
    return withInstance(browserId, inst -> {
      Kv request = inst.humanRequests.get(requestId);
      if (request == null) {
        return RespBodyVo.fail("submit_human_input 没有这个请求: " + requestId);
      }
      long now = System.currentTimeMillis();
      List<Kv> steps = stepList(request);
      // 多步待办:必须按 stepId / answers 逐条回填 —— 直接给一个 answer 说不清它对应哪一步,静默接受
      // 只会让剩下的步骤一直挂在 pending 上,所以这里明确报错并给出待办清单
      if (!steps.isEmpty()) {
        Map<String, Object> filled = new LinkedHashMap<>();
        if (answers != null) {
          for (String key : answers.keySet()) {
            // 不把值强转成字符串:多选题的答复是一个数组(选了哪几项),强转会把选项信息压扁
            filled.put(key, answers.get(key));
          }
        }
        if (stepId != null) {
          filled.put(stepId, answer);
        }
        if (filled.isEmpty()) {
          List<String> pendingIds = new ArrayList<>();
          for (Kv step : steps) {
            pendingIds.add(step.getStr("stepId") + "(" + step.getStr("prompt") + ")");
          }
          return RespBodyVo.fail("submit_human_input 这条请求有 " + steps.size() + " 个待办步骤,"
              + "请用 stepId 指定回填哪一步,或用 answers 一次回填多步。待办:" + String.join(" / ", pendingIds));
        }
        List<String> unknown = new ArrayList<>();
        for (Map.Entry<String, Object> entry : filled.entrySet()) {
          Kv target = null;
          for (Kv step : steps) {
            if (entry.getKey().equals(step.getStr("stepId"))) {
              target = step;
              break;
            }
          }
          if (target == null) {
            unknown.add(entry.getKey());
            continue;
          }
          target.set("answer", entry.getValue()).set("status", "answered").set("answeredAt", now);
        }
        if (!unknown.isEmpty()) {
          return RespBodyVo.fail("submit_human_input 不认识的 stepId: " + String.join(" / ", unknown));
        }
        boolean allDone = true;
        List<Kv> pendingSteps = new ArrayList<>();
        for (Kv step : steps) {
          if (!"answered".equals(step.getStr("status"))) {
            allDone = false;
            pendingSteps.add(Kv.by("stepId", step.getStr("stepId")).set("prompt", step.getStr("prompt")));
          }
        }
        if (allDone) {
          request.set("status", "answered").set("answeredAt", now);
          HumanInputOverlay.dismiss(inst.page, requestId);
        }
        Kv data = Kv.by("requestId", requestId)
            .set("status", allDone ? "answered" : "partial").set("steps", steps);
        if (!allDone) {
          data.set("pendingSteps", pendingSteps)
              .set("note", "还有 " + pendingSteps.size() + " 步没回填;全部回填后 status 才是 answered");
        }
        return RespBodyVo.ok(data);
      }
      if (answer == null) {
        return RespBodyVo.fail("submit_human_input 需要 answer(或用 stepId / answers 逐条回填)");
      }
      request.set("answer", answer).set("status", "answered").set("answeredAt", now);
      HumanInputOverlay.dismiss(inst.page, requestId);
      return RespBodyVo.ok(Kv.by("requestId", requestId).set("status", "answered").set("answer", answer));
    });
  }

  /** 把 Kv 里存的 steps 读成 List<Kv>(存进去的是 Kv,取出来还是 Kv) */
  @SuppressWarnings("unchecked")
  private static List<Kv> stepList(Kv request) {
    Object raw = request.get("steps");
    if (!(raw instanceof List)) {
      return new ArrayList<>();
    }
    List<Kv> steps = new ArrayList<>();
    for (Object item : (List<Object>) raw) {
      if (item instanceof Kv) {
        steps.add((Kv) item);
      } else if (item instanceof Map) {
        Kv step = new Kv();
        step.putAll((Map<?, ?>) item);
        steps.add(step);
      }
    }
    return steps;
  }

  /**
   * 取人工答复
   *
   * <p>
   * data.status 为 pending / answered / expired。传 timeoutSeconds 时长轮询等待答复,到时间
   * 还没答复就返回当前状态(不算失败)。人在浏览器里自己把事情做完了、始终没提交答复时,这里 会一直是 pending 直到过期,智能体可以直接继续后续步骤。
   *
   * <p>
   * <b>过期是显式的</b>:二维码这类有短时效的场景,等到超时才知道「早就过期了」是纯浪费。所以过期时回执里
   * 直接给 {@code expired:true} 与一句可操作的提示,而不是让人继续等。
   */
  public RespBodyVo getHumanInput(Long browserId, String requestId, Integer timeoutSeconds) {
    return withInstance(browserId, inst -> {
      Kv request = inst.humanRequests.get(requestId);
      if (request == null) {
        return RespBodyVo.fail("get_human_input 没有这个请求: " + requestId);
      }
      long deadline = timeoutSeconds == null || timeoutSeconds <= 0 ? 0
          : System.currentTimeMillis() + timeoutSeconds * 1_000L;
      while ("pending".equals(humanStatus(request)) && System.currentTimeMillis() < deadline) {
        // Pump Playwright's event loop so page-overlay exposeBinding callbacks fire immediately.
        if (inst.page != null && !inst.page.isClosed()) {
          try {
            inst.page.waitForTimeout(250);
          } catch (RuntimeException ignored) {
            sleepQuietly(250);
          }
        } else {
          sleepQuietly(250);
        }
      }
      String status = humanStatus(request);
      Kv data = Kv.by("requestId", requestId).set("status", status).set("answer", request.get("answer"))
          .set("prompt", request.get("prompt")).set("expiresAt", request.get("expiresAt"));
      List<Kv> steps = stepList(request);
      if (!steps.isEmpty()) {
        data.set("steps", steps);
        boolean anyAnswered = false;
        for (Kv step : steps) {
          if ("answered".equals(step.getStr("status"))) {
            anyAnswered = true;
            break;
          }
        }
        if (anyAnswered && "pending".equals(status)) {
          data.set("status", "partial");
          status = "partial";
        }
      }
      if ("ask_user".equals(request.getStr("kind"))) {
        // 除了逐条的 steps,再给一份与 agent 侧 ask_user_question 同形的 answers:
        // 调用方拿到的就是它熟悉的那个结构,不必自己把 steps 再拼一遍
        data.set("answers", askUserAnswers(steps));
      }
      if ("expired".equals(status)) {
        data.set("expired", true)
            .set("hint", "这个人工请求已经过期:二维码/短信码这类有短时效的凭证通常也已经失效,"
                + "请重新发起 request_human_input(可以用 expiresAt 明确告诉它什么时候过期)");
      }
      return RespBodyVo.ok(data);
    });
  }

  /**
   * 把逐条答复整理成 agent 侧工具的同形结构:{@code [{id, selected:[], custom?}]}
   *
   * <p>
   * 调用方按 {@code id} 回填一个字符串时:能对上某个选项 label 的算「选了那一项」({@code selected}),
   * 对不上的算「自己输入的」({@code custom})—— 与 {@code ask_user_question} 的语义一致,免得下游还要
   * 自己判断「这到底是选择还是自由输入」。回填数组(多选题)则整份进 {@code selected}。
   */
  static JSONArray askUserAnswers(List<Kv> steps) {
    JSONArray out = new JSONArray();
    for (Kv step : steps) {
      JSONObject one = new JSONObject();
      one.put("id", step.getStr("stepId"));
      List<String> selected = new ArrayList<>();
      String custom = null;
      Object raw = step.get("answer");
      if (raw instanceof List) {
        for (Object item : (List<?>) raw) {
          selected.add(String.valueOf(item));
        }
      } else if (raw != null) {
        String text = String.valueOf(raw);
        for (String label : optionLabels(step)) {
          if (label.equals(text)) {
            selected.add(label);
            break;
          }
        }
        if (selected.isEmpty()) {
          custom = text;
        }
      }
      one.put("selected", selected);
      if (custom != null) {
        one.put("custom", custom);
      }
      out.add(one);
    }
    return out;
  }

  /** 某个问题的选项标签:选项允许写成字符串或 {@code {label, description}} 两种形态 */
  private static List<String> optionLabels(Kv step) {
    List<String> labels = new ArrayList<>();
    Object raw = step.get("options");
    if (!(raw instanceof List)) {
      return labels;
    }
    for (Object item : (List<?>) raw) {
      if (item instanceof Map) {
        Object label = ((Map<?, ?>) item).get("label");
        if (label != null) {
          labels.add(String.valueOf(label));
        }
      } else if (item != null) {
        labels.add(String.valueOf(item));
      }
    }
    return labels;
  }

  /** pending 且已过 expiresAt 时算 expired */
  private static String humanStatus(Kv request) {    Object status = request.get("status");
    Object expiresAt = request.get("expiresAt");
    if ("pending".equals(status) && expiresAt instanceof Number
        && System.currentTimeMillis() > ((Number) expiresAt).longValue()) {
      return "expired";
    }
    return String.valueOf(status);
  }

  /**
   * 结束一个任务
   *
   * <p>
   * Retain the last task's pages for the user and release task-owned listeners.
   * Other tasks close only their own pages. The shared browser requires explicit closure.
   */
  public RespBodyVo close(Long browserId) {
    return close(browserId, false);
  }

  public RespBodyVo close(Long browserId, boolean closeBrowser) {
    synchronized (PlaywrightService.class) {
      BrowserInstance attached = INSTANCES.get(browserId);
      if (attached != null && attached.externalBrowser != null) { return closeTask(browserId); }
      SharedBrowser retained = attached == null ? null : browserOf(attached);
      if (closeBrowser && attached != null && INSTANCES.values().stream()
          .anyMatch(other -> other != attached && other.context == attached.context)) {
        return RespBodyVo.fail("Other tasks are active; closeBrowser cannot close their browser");
      }
      // A completed task may explicitly release retained idle browsers later.
      if (closeBrowser && attached == null) {
        List<SharedBrowser> idle = idleBrowsers();
        if (idle.isEmpty() && !INSTANCES.isEmpty()) {
          return RespBodyVo.fail("Other tasks are active; closeBrowser cannot close their browser");
        }
        for (SharedBrowser browser : idle) {
          closeBrowser(browser);
        }
        return RespBodyVo.ok(Kv.by("browserRetained", sharedBrowser != null || !SIDE_BROWSERS.isEmpty())
            .set("pagesRetained", false).set("remainingTasks", INSTANCES.size()));
      }
      RespBodyVo result = closeTask(browserId);
      boolean ephemeralIdle = retained != null && retained.ephemeralDir != null
          && INSTANCES.values().stream().noneMatch(other -> other.context == retained.context);
      if ((closeBrowser || ephemeralIdle) && result.isOk()) {
        boolean deleted = closeBrowser(retained);
        Kv closed = Kv.by("browserRetained", false).set("pagesRetained", false).set("remainingTasks", INSTANCES.size())
            .set("ephemeralProfileDeleted", ephemeralIdle && deleted);
        if (ephemeralIdle && !deleted) {
          closed.set("warning", "Temporary profile cleanup is incomplete; remove it after all browser processes exit.")
              .set("ephemeralProfilePath", retained.ephemeralDir.toString());
        }
        result.setData(closed);
      }
      return result;
    }
  }

  private RespBodyVo closeTask(Long browserId) {
    BrowserInstance inst = INSTANCES.remove(browserId);
    if (inst == null) {
      return taskNotFound("没有找到对应的浏览器实例：" + browserId);
    }
    inst.detached = true;
    if (inst.externalBrowser != null) {
      disconnectExternal(inst, inst.externalBrowser);
      return RespBodyVo.ok(Kv.by("mode", "external-cdp").set("hostRetained", true)
          .set("pagesRetained", true).set("remainingTasks", INSTANCES.size()));
    }
    List<Page> taskPages = pagesOf(inst);
    SharedBrowser owner = browserOf(inst);
    boolean keepPages = owner != null && INSTANCES.values().stream().noneMatch(other -> other.context == inst.context);
    if (keepPages) {
      // Hand completed pages to the user; future tasks must not claim them.
      owner.foreignPages.removeIf(Page::isClosed);
      owner.foreignPages.addAll(taskPages);
    }
    for (Page page : taskPages) {
      try {
        detachTaskPage(inst, page);
        if (!keepPages) {
          page.close();
        }
      } catch (RuntimeException e) {
        // 页签可能已经因为浏览器崩溃而失效,这里不该让 close 变成失败
        log.warn("关闭任务 {} 的页签失败:{}", browserId, e.getMessage());
      }
    }
    inst.pages.clear();
    // 注意:这里**不关** Playwright。它是全进程共享的 driver,关掉会把其它任务的浏览器一起搞死;
    // 它由 JVM 退出时的 shutdown hook 负责收尾。
    return RespBodyVo.ok(Kv.by("browserRetained", owner != null).set("pagesRetained", keepPages)
        .set("remainingTasks", INSTANCES.size()));
  }

  /**
   * Explicitly close the shared browser (shutdown, closeBrowser, or context restart).
   *
   * <p>Disconnecting Playwright from a CDP browser does not necessarily stop the child process.
   */
  private static boolean closeSharedBrowser() {
    return closeBrowser(sharedBrowser);
  }

  /** Browsers no task uses, shared or side. */
  private static List<SharedBrowser> idleBrowsers() {
    List<SharedBrowser> idle = new ArrayList<>();
    SharedBrowser main = sharedBrowser;
    if (main != null) {
      idle.add(main);
    }
    idle.addAll(SIDE_BROWSERS.values());
    idle.removeIf(browser -> INSTANCES.values().stream().anyMatch(task -> task.context == browser.context));
    return idle;
  }

  /** Let our managed Chrome flush the profile and release its singleton before the process fallback. */
  private static void requestChromeExit(SharedBrowser browser) {
    Process child = browser.process;
    if (!browser.chrome || browser.userProfile || child == null || !child.isAlive() || !isLinux()) {
      return;
    }
    try {
      browser.browser.newBrowserCDPSession().send("Browser.close");
    } catch (PlaywrightException disconnected) {
      // The transport can close before the reply reaches the client.
      log.debug("Chrome disconnected during Browser.close: {}", disconnected.getMessage());
    }
    try {
      child.waitFor(3, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Closes one browser, the shared one or a side browser, and forgets it. */
  private static boolean closeBrowser(SharedBrowser browser) {
    synchronized (PlaywrightService.class) {
      // 先置空再 close:onClose 回调里也会置空,但它不抢锁,顺序反了也没关系
      if (browser != null && sharedBrowser == browser) {
        sharedBrowser = null;
      }
      if (browser != null) {
        SIDE_BROWSERS.values().remove(browser);
      }
    }
    if (browser == null || (browser.context == null && browser.process == null)) {
      return browser == null || deleteEphemeral(browser.ephemeralDir);
    }
    try {
      if (browser.browser != null) {
        requestChromeExit(browser);
        browser.browser.close();
      } else if (browser.context != null) {
        browser.context.close();
      }
      log.info("共享浏览器已关闭(profile:{})", browser.profileDir);
    } catch (RuntimeException e) {
      log.warn("关闭共享浏览器失败:{}", e.getMessage());
    } finally {
      ChromeLauncher.stop(browser.process);
    }
    return deleteEphemeral(browser.ephemeralDir);
  }

  /**
   * 重建共享浏览器
   *
   * <p>
   * 用在 {@code set_credentials} 这类只能在上文创建时生效的设置上(HTTP 基本认证、代理)。因为浏览器
   * 是所有任务共用的,重建会换掉整个 Chrome 进程,所以只允许在「只有这一个任务」时调用。
   */
  public BrowserInstance restartContext(BrowserInstance instance) {
    if (instance.externalBrowser != null) { throw new IllegalStateException("Cannot restart external host"); }
    SharedBrowser browser = sharedBrowser;
    if (browser == null) {
      return instance;
    }
    if (browserOf(instance) != browser) {
      throw new IllegalStateException("Only the main browser can be rebuilt; this task runs in a side browser");
    }
    if (browser.accessibilityConfigured) {
      throw new IllegalStateException("Cannot rebuild an AT-SPI Chrome context; start a new browser instead");
    }
    if (browser.context.pages().stream().anyMatch(page -> !page.isClosed() && !instance.pages.contains(page)
        && (browser.foreignPages.contains(page) || !"about:blank".equals(page.url())))) {
      throw new IllegalStateException("User pages are open; explicitly close the browser before changing context settings");
    }
    // 重建前后都要保住这个任务的页签归属:先摘掉,重建完再认领一个新页签
    instance.detached = true;
    instance.pages.clear();
    // The replacement browser reuses a throwaway profile, so this restart must not delete it.
    Path ephemeralDir = browser.ephemeralDir;
    browser.ephemeralDir = null;
    closeSharedBrowser();
    SharedBrowser fresh;
    synchronized (PlaywrightService.class) {
      // Keep the media flags of the browser being replaced
      pendingFakeMedia.set(browser.fakeMedia);
      pendingDisplay.set(browser.display);
      try {
        fresh = browser.selectedProfile == null
            ? launch(browser.executable, browser.profileDir, browser.userProfile, browser.headless, browser.profileNote,
                browser.opts, browser.resolvedType)
            : launchSelectedProfile(browser.headless, browser.selectedProfile);
      } finally {
        pendingFakeMedia.remove();
        pendingDisplay.remove();
      }
      fresh.fakeMedia = browser.fakeMedia;
      fresh.display = browser.display;
      fresh.ephemeralDir = ephemeralDir;
      sharedBrowser = fresh;
    }
    instance.detached = false;
    instance.context = fresh.context;
    instance.profileDir = fresh.profileDir;
    instance.opts = fresh.opts;
    Page page = fresh.context.newPage();
    instance.page = page;
    claimPage(instance, page);
    // 换了**整个浏览器进程**= 截图能力重新有一次机会,必须把截图熔断一起复位。
    // 旧实现只换上下文、不清冷却:于是重启浏览器也救不回画面,只有 close+start(换 task id)才行 ——
    // 这正是实测里「怎么试都没图,只能重开任务」的机理。
    resetCaptureCircuit(instance);
    log.info("任务 {} 的浏览器上下文已重建:{}", instance.id, fresh.context);
    return instance;
  }

  /** 复位截图熔断状态(重建浏览器、或需要给它一次干净机会时调用) */
  static void resetCaptureCircuit(BrowserInstance instance) {
    instance.captureCooldownUntil = 0;
    instance.captureFailures.set(0);
    instance.captureSpuriousFailures.set(0);
    instance.captureFailureReason = null;
  }

  /** 此刻有多少个任务的截图正被熔断(get_config 用它给调用方一个「现在有没有谁瞎着」的信号) */
  static int countOpenCaptureCircuits() {
    long now = System.currentTimeMillis();
    int count = 0;
    for (BrowserInstance instance : INSTANCES.values()) {
      if (instance.captureCooldownUntil > now) {
        count++;
      }
    }
    return count;
  }
}
