package nexus.io.ai.browser.service;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classify the complete Playwright call log, not only the first timeout line.
 */
public final class ActionError {
  private ActionError() {
  }

  /**
   * 执行器抛了未预期异常:动作**可能**已经生效
   *
   * <p>
   * 实测点「下载」类按钮时底层会抛 {@code Object doesn't exist: artifact@… / response@…},
   * 而文件其实已经落盘。这类异常**不能当成普通失败**——调用方看到失败就会重试,而重试的代价是
   * 重复下载 / 重复提交。所以单独给一个码,并固定为不可重试。
   */
  public static final String ACTION_UNCERTAIN = "ACTION_UNCERTAIN";
  /** The retained browser was launched with other settings; nothing was started. */
  public static final String BROWSER_CONFIG_CONFLICT = "BROWSER_CONFIG_CONFLICT";
  /** A headed start was requested on a machine without a usable display; nothing was started. */
  public static final String DISPLAY_UNAVAILABLE = "DISPLAY_UNAVAILABLE";
  public static final String TASK_ALREADY_EXISTS = "TASK_ALREADY_EXISTS";
  public static final String TASK_NOT_FOUND = "TASK_NOT_FOUND";
  /** The click completed but the requested new tab never appeared; repeating may click twice. */
  public static final String POPUP_NOT_OPENED = "POPUP_NOT_OPENED";
  /** The page stopped changing but still shows no content or a loading indicator. */
  public static final String CONTENT_NOT_READY = "CONTENT_NOT_READY";

  /**
   * Playwright 事件泵投递过来的「伪故障」:异常不是本次命令产生的,却砸在本次命令上
   *
   * <p>
   * <b>机制</b>:Playwright Java 把 Page 级事件挂在**上下文**上,服务器按上下文通道下发
   * {@code response} / {@code request} / {@code requestFailed} 等事件;客户端在
   * {@code BrowserContextImpl.handleEvent} 里按 guid 查对象。一旦那个对象已经被释放
   * (驱动自己发的 {@code __dispose__}),{@code Connection.getExistingObject} 就抛
   * {@code Object doesn't exist: response@…};而这一抛发生在**消息泵**里 —— 它会顺着
   * {@code Connection.processOneMessage → runUntil} 逃出来,砸在**当时正在等待回复的那次 API 调用**上。
   * 于是「execute_js 报 response@ 不存在」「截图报 request@ 不存在」「go_to_url 报 response@ 不存在」
   * 这类**互相矛盾**的报错会成串出现,而页面其实好好的。
   *
   * <p>
   * <b>不是我们的 bug,也不能靠升级修</b>:1.53.0 与 1.63.0 的 {@code BrowserContextImpl.handleEvent}
   * 里,只有 {@code dialog} 与 {@code pageError} 两个分支包了 try/catch,{@code response}/{@code request}
   * 分支的 {@code getExistingObject} 至今没有兜(字节码的 Exception table 里只有那两段)。
   * 上游 issue:playwright-java#1197 / #624。所以我们自己兜:
   * 只读命令由服务端**自动重试**(见 {@code ActionService} 的 {@code SPURIOUS_RETRY_SAFE}),
   * 动作类命令不重试,只把「可能已生效」如实说清。
   */
  public static final String SPURIOUS_DISPATCH = "SPURIOUS_DISPATCH";

  /**
   * {@code execute_js} 的脚本在自己的时间预算内没有结束
   *
   * <p>
   * <b>为什么要单独一个码</b>:实测(2026-10-05)在活服务上量到,{@code page.evaluate} 连 Playwright
   * 名义上的 30 秒默认超时都**不生效** —— 一个 40 秒后才 resolve 的 Promise 正常返回,
   * 一个永不 resolve 的 Promise 挂过 120 秒仍无响应。也就是说这条命令原本**没有上限**,
   * 调用方只能靠 HTTP 超时放弃,而放弃不会取消服务端的执行。
   *
   * <p>
   * 现在服务端在页内包一层 {@code Promise.race} 兜底(见 {@code PlaywrightService#withEvalTimeout})。
   * 它超时后**不能**归成 {@link #ACTION_TIMEOUT}:那个码是可重试的语义(元素在,只是暂时不可点),
   * 而这里脚本**可能已经在页面里跑了一半副作用**,重发等于再执行一次。
   * 所以它是「结果未知、不要自动重试」。
   */
  public static final String EVAL_TIMEOUT = "EVAL_TIMEOUT";

  /**
   * 命令级兜底超时:命令在 wall-clock 预算内没有返回
   *
   * <p>
   * <b>和 {@link #EVAL_TIMEOUT} 的分工</b>:前者是「页内定时器还能跑」时的正常收口;后者是页内
   * 定时器也跑不了(渲染进程卡死、CDP 半死)时的最后一道闸 —— 由服务端在工作线程上
   * {@code join(timeout)} 得到结论,而不是让调用方无限等。
   *
   * <p>
   * 它同样**不可重试**:超时只能说明「不知道跑到哪了」,不能说明没生效。
   */
  public static final String COMMAND_TIMEOUT = "COMMAND_TIMEOUT";

  /**
   * 选择器在页面里**一个都没匹配到**
   *
   * <p>
   * <b>为什么要单独一个码</b>:以前这种情况会走到 {@code locator.click()} 上,等满可操作性超时之后
   * 报 {@code ACTION_TIMEOUT}「等待元素可操作超时,不能据此确定元素不存在」。这句话在两种情况下都成立,
   * 于是调用方**分不清**「选择器写错了」和「元素在、只是暂时不可点」,只能两条路都试一遍。
   * 实测踩到过:把 {@code .tag-pre-wrp input.input-val} 当成「标签输入框在 .tag-pre-wrp 里面」——
   * 实际上那个 input 是 {@code .tag-pre-wrp} 的**兄弟**节点,选择器匹配 0 个,却报成超时,
   * 于是先去查监听器、又去查遮挡,白花了两轮。
   *
   * <p>
   * 现在动作类命令在动手之前先 {@code count()} 一次:为 0 就立刻失败,并把「匹配到 0 个」写在提示里。
   * 这类错误**不可重试** —— 页面没变,重试多少次都是 0。
   */
  public static final String ELEMENT_NOT_FOUND = "ELEMENT_NOT_FOUND";

  /** The page shows a bot check (such as Cloudflare's interstitial) instead of the site. */
  public static final String BOT_CHALLENGE = "BOT_CHALLENGE";

  /** Starts the list of similar elements that a not-found selector failure carries. */
  public static final String CANDIDATES_MARK = "。页面上";

  /**
   * The similar-elements part of a raw failure message, or an empty string. {@link #describe}
   * replaces the raw text with a fixed reason, so callers append this to keep the list.
   */
  public static String candidates(String message) {
    if (message == null) {
      return "";
    }
    int start = message.indexOf(CANDIDATES_MARK);
    if (start < 0) {
      return "";
    }
    int end = message.indexOf('\n', start);
    return end < 0 ? message.substring(start) : message.substring(start, end);
  }

  /**
   * 页面正在导航 / 重载,DOM 这一刻拿不到(主 frame 为 null)
   *
   * <p>
   * 症状是一句与命令毫不相干的 {@code Cannot invoke "com.microsoft.playwright.Frame.childFrames()"
   * because "frame" is null}:用户手动刷新、SPA 整页重建、micro-app 重新挂载时都会出现。
   * 以前它被归成 {@link #ACTION_UNCERTAIN}(「无法判断动作是否生效,不要重试」)—— 对一次已经成功的
   * 只读命令来说这是最糟的答复:明明**重发一次就好**,却告诉调用方别动。
   * 现在单独给码并标成可重试,只读命令由服务端自己等页面回来。
   */
  public static final String PAGE_NAVIGATING = "PAGE_NAVIGATING";

  /**
   * Chrome 压根没打开这个地址:页面停在他自己的**网络错误页**上
   *
   * <p>
   * <b>为什么要单独一个码</b>:实测(2026-10-01,本机开着 v2ray 的 TUN)第一次 {@code go_to_url}
   * 到 x.com 时,回执只有一句 {@code go_to_url 失败：Timeout 30000ms exceeded.} 加
   * {@code errorCode:ACTION_TIMEOUT} —— 调用方等了 30 秒,拿到的线索却指向「超时」这个方向,
   * 而真相是**这一页是 Chrome 的错误页**({@code ERR_NETWORK_CHANGED},TUN 网卡抖动),
   * 页面上一个字的内容都没有。当时是另跑一次 {@code get_browser_state}、从错误页的正文里
   * 才读出 {@code ERR_NETWORK_CHANGED} 的。
   *
   * <p>
   * 这一族错误的代价全在**方向**上:报成 {@code ACTION_TIMEOUT} 会让人以为「元素在、只是不可点」
   * 或「站点慢」,于是去查选择器、去重试;报成 {@code NETWORK_ERROR} 才会让人去看代理。
   * 判据有两条,任一命中即可:异常文本里带 {@code net::ERR_xxx}(Chrome 自己的错误码),
   * 或者导航失败后探测到页面就是 {@code chrome-error://} 那张错误页。
   */
  public static final String NETWORK_ERROR = "NETWORK_ERROR";

  /**
   * 参数本身不合法:命令**没有开始执行**,改正参数重发即可
   *
   * <p>
   * 以前这类失败(命令表里的 {@code reqInt}/{@code reqStr} 校验)与「站点/引擎拒绝了这次动作」
   * 共用 {@code ACTION_FAILED} + {@code retryable:false}:调用方分不出「我参数写错了」和
   * 「页面不让做」——前者要改命令,后者要改思路,行动方向完全不同。现在单独给码,
   * 并且明确带上 {@code started:false}。
   */
  public static final String INVALID_ARGUMENT = "INVALID_ARGUMENT";

  /**
   * Chrome 的网络错误码,例如 {@code net::ERR_NETWORK_CHANGED} 里的 {@code ERR_NETWORK_CHANGED}
   *
   * <p>
   * <b>必须忽略大小写</b>:{@link #code} 拿到的是**已转小写**的文本,而 {@code netErrorFromMessage}
   * 又会被单独用在同一份原文上。曾经写成大小写敏感,结果 {@code net::ERR_NETWORK_CHANGED} 在
   * {@code code()} 里认不出来,整条网络错误又退回成 {@code ACTION_TIMEOUT}(由
   * {@code ActionErrorTest.networkFailureIsNotSwallowedByTheTimeoutBranch} 钉着)。
   */
  private static final Pattern NET_ERROR_CODE = Pattern.compile("net::(ERR_[A-Za-z_]+)",
      Pattern.CASE_INSENSITIVE);

  /**
   * 从异常文本里抠出 Chrome 的网络错误码
   *
   * <p>
   * {@code page.navigate} 撞上网络层错误时抛的是
   * {@code Error: net::ERR_CONNECTION_REFUSED at http://127.0.0.1:1/} —— 错误码就在文本里,
   * 不必再去页面上找。纯函数,便于单测。
   *
   * @return 大写的错误码(如 {@code ERR_CONNECTION_REFUSED});文本里没有就返回 {@code null}
   */
  public static String netErrorFromMessage(String message) {
    if (message == null) {
      return null;
    }
    Matcher matcher = NET_ERROR_CODE.matcher(message);
    return matcher.find() ? matcher.group(1).toUpperCase(Locale.ROOT) : null;
  }

  /**
   * 这是「事件泵投递过来的伪故障」吗
   *
   * <p>
   * 只看驱动那两个只可能来自「对象已被释放」的措辞:{@code Object doesn't exist}(拿 guid 查不到对象)
   * 与 {@code Cannot find object to call}(拿 guid 查不到被调用的通道)。
   *
   * <p>
   * <b>注意这一族有两种读法</b>:①驱动事件泵的伪故障(与本次命令无关,重发即可);②本次命令的目标句柄
   * 真的失效了(例如元素已被页面换掉)。文本上分不开,所以只拿它做**重发**的依据(只读命令重发无害),
   * 不用它下「动作成功了」的结论。
   */
  public static boolean isSpuriousDispatch(String message) {
    if (message == null) {
      return false;
    }
    String text = message.toLowerCase(Locale.ROOT);
    return text.contains("object doesn't exist") || text.contains("cannot find object to call");
  }

  /**
   * 这条异常是不是「页面正在导航/重载,这一刻拿不到 DOM」
   *
   * <p>
   * 实测原文是 {@code Cannot invoke "com.microsoft.playwright.Frame.childFrames()" because "frame" is null},
   * 出现在用户手动刷新 B 站投稿页之后(SPA 整页重建 + micro-app 重新挂载)。它既不是伪故障
   * (不是事件泵投递的),也不是页面坏了 —— 就是**这一刻**还没有 frame。
   *
   * <p>
   * 只认这一族措辞,不认 {@code Target closed}:后者往往意味着浏览器/上下文真的没了,等多久都不会回来,
   * 把它当「等一会儿就好」会掩盖真实故障。
   */
  public static boolean isPageNavigating(String message) {
    if (message == null) {
      return false;
    }
    String text = message.toLowerCase(Locale.ROOT);
    // 最后一条是本服务自己掷的哨兵:主 frame 为 null 时 DomService 抛的就是它。实测在阿里云账单页的
    // **重定向循环**里,主 frame 一直没有,get_browser_state 连抛两种异常(见 DomService.frameTree 与
    // PlaywrightService.getBrowserStateAttempt),都要能归到这里。
    return text.contains("because \"frame\" is null")
        || text.contains("because \"page\" is null")
        || text.contains("execution context was destroyed")
        || text.contains("frame was detached")
        || text.contains("navigating and changing the document")
        || text.contains("page_navigating");
  }

  private static final Pattern STRICT = Pattern.compile("resolved to (\\d+) elements?");
  private static final Pattern HIT_TAG = Pattern.compile("<([a-zA-Z][a-zA-Z0-9-]{0,40})\\b");
  private static final Pattern WAIT_LOCATOR = Pattern.compile("waiting for (?:locator|getBy\\w+|frameLocator)\\(");

  static boolean dispatched(String message) {
    return message.contains("click action done") || message.contains("waiting for scheduled navigations");
  }

  /** Extract only known actionability evidence. Call logs may include input values and entire DOM fragments. */
  public static String actionReason(String message, String blocker) {
    if (message == null || message.startsWith("[ELEMENT_OBSCURED]")) { return null; }
    if (dispatched(message)) { return "action dispatched; waiting for navigation; do not repeat the action"; }
    if (message.contains("strict mode violation")) {
      Matcher matches = STRICT.matcher(message);
      return "strict mode violation: " + (matches.find() ? matches.group(1) : "multiple")
          + " matches; use a more specific locator or .first() if the first match is intended";
    }
    String reason = null;
    for (String line : message.split("\\R")) {
      if (line.contains("intercepts pointer events")) {
        Matcher tag = HIT_TAG.matcher(line);
        String source = blocker != null ? blocker : tag.find() ? "<"+tag.group(1)+">" : "another element";
        reason = source + " intercepts pointer events; waiting for target to receive pointer events";
      } else if (line.contains("element is not stable")) {
        reason = "element is not stable; waiting for a stable position";
      } else if (line.contains("element is not visible")) {
        reason = "element is not visible; waiting for visible";
      } else if (line.contains("element is not enabled") || line.contains("element is disabled")) {
        reason = "element is not enabled; waiting for enabled";
      } else if (line.contains("element is not editable")) {
        reason = "element is not editable; waiting for editable";
      } else if (line.contains("outside of the viewport") || line.contains("outside the viewport")) {
        reason = "element is outside of the viewport; waiting for it to scroll into view";
      } else if (line.contains("element was detached") || line.contains("element is not attached")) {
        reason = "element detached; waiting for attached";
      } else if (reason == null && WAIT_LOCATOR.matcher(line).find()) {
        reason = "waiting for locator to resolve to an attached element";
      }
    }
    return reason;
  }

  public static String code(String message) {
    String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
    // 放在最前面:这一族措辞很独特,而且「是不是伪故障」比「元素怎么了」更该先告诉调用方
    if (isSpuriousDispatch(text)) {
      return SPURIOUS_DISPATCH;
    }
    // 这两个是服务端自己掷出来的哨兵(见上面各常量的注释)。必须排在通用措辞之前,
    // 否则 PAGE_NAVIGATING 会被后面的 timeout 分支当成普通失败。
    if (text.contains("element_not_found")) {
      return ELEMENT_NOT_FOUND;
    }
    if (isPageNavigating(text)) {
      return PAGE_NAVIGATING;
    }
    // 这两个也是服务端自己掷出来的哨兵,而且必须排在**通用 timeout 分支之前**:
    // 它们的文本里都带 "timeout",落到后面就会被归成可重试的 ACTION_TIMEOUT ——
    // 而「脚本超时」和「命令超时」都代表**结果未知**,重发可能重复执行副作用。
    if (text.contains(EVAL_TIMEOUT.toLowerCase())) {
      return EVAL_TIMEOUT;
    }
    if (text.contains(COMMAND_TIMEOUT.toLowerCase())) {
      return COMMAND_TIMEOUT;
    }
    // 网络层的失败必须排在 timeout 之前:URL 打不开时 Playwright 常常只抛一句
    // 「Timeout 30000ms exceeded」,而真相在 net::ERR_xxx 里(或者由调用方补上 NETWORK_ERROR 哨兵)
    if (netErrorFromMessage(text) != null || text.contains("network_error")) {
      return NETWORK_ERROR;
    }
    if (dispatched(text) || text.contains("action_uncertain")) { return ACTION_UNCERTAIN; }
    if (text.contains("element is not stable")) { return "ELEMENT_UNSTABLE"; }
    if (text.contains("outside of the viewport")) { return "ELEMENT_OUTSIDE_VIEWPORT"; }
    if (text.contains("strict mode violation")) { return "AMBIGUOUS_LOCATOR"; }
    if (text.contains("element_read_only") || text.contains("read-only") || text.contains("readonly"))
      return "ELEMENT_READ_ONLY";
    if (text.contains("element_disabled") || text.contains("not enabled") || text.contains("element is disabled"))
      return "ELEMENT_DISABLED";
    if (text.contains("element_obscured") || text.contains("intercepts pointer events"))
      return "ELEMENT_OBSCURED";
    if (text.contains("not visible") || text.contains("element_hidden"))
      return "ELEMENT_HIDDEN";
    if (text.contains("not editable") || text.contains("element_not_editable"))
      return "ELEMENT_NOT_EDITABLE";
    if (text.contains("not attached") || text.contains("detached") || text.contains("索引越界"))
      return "STALE_ELEMENT";
    if (text.contains("不允许重复提交") || text.contains("请稍候") || text.contains("too many requests")
        || text.contains("rate limit"))
      return "RATE_LIMITED";
    if (text.contains("timeout") || text.contains("超时"))
      return "ACTION_TIMEOUT";
    return "ACTION_FAILED";
  }

  /**
   * 这类错误「等一会儿重试」是否可能成功
   *
   * <p>
   * 站点侧限流是最典型的可重试错误:实测政务站点的「不允许重复提交,请稍候再试」是服务端节流,
   * 等 30~60 秒再来一次就能过。以前这类判断只能靠调用方读中文提示去猜,现在回执里直接给出
   * {@code retryable} 与 {@code retryAfterMs},调用方可以据此自动退避重试。
   *
   * <p>
   * 反过来,**元素类错误不该无脑重试**:{@code ELEMENT_READ_ONLY}/{@code ELEMENT_DISABLED} 是
   * 页面语义决定的,重试多少次都一样;{@code STALE_ELEMENT} 可以重试,但必须先重取快照
   * (所以这里也算可重试,只是提示里会说明)。
   *
   * <p>
   * {@code SPURIOUS_DISPATCH} 也**刻意不标成可重试**:只读命令服务端已经自己重发过了
   * (见 {@code ActionService} 的 {@code SPURIOUS_RETRY_SAFE}),而动作类命令可能已经生效 ——
   * 在这里回一句「可以重试」会诱导调用方重复提交。
   *
   * <p>
   * {@code NETWORK_ERROR} **要标成可重试**:它不是站点语义决定的,而是本机网络/代理的瞬时状态
   * (实测 TUN 网卡抖动),等几秒重发一次多半就过了;不让它重试只会逼调用方去改选择器。
   */
  public static boolean retryable(String code) {
    switch (code) {
    case "RATE_LIMITED":
    case "ACTION_TIMEOUT":
    case "STALE_ELEMENT":
    case NETWORK_ERROR:
    case PAGE_NAVIGATING:
      return true;
    default:
      return false;
    }
  }

  /**
   * 建议的退避时间(毫秒)
   *
   * @return 不可重试时返回 0
   */
  public static long retryAfterMs(String code) {
    switch (code) {
    case "RATE_LIMITED":
      // 站点节流窗口实测在几十秒量级,给一个偏保守的建议值
      return 35_000;
    case "ACTION_TIMEOUT":
      return 1_500;
    case "STALE_ELEMENT":
      return 300;
    case NETWORK_ERROR:
      // 代理/TUN 抖动之后要几秒才恢复(换节点、重连),给 5 秒;太短的重试只会连着失败几次
      return 5_000;
    case PAGE_NAVIGATING:
      // SPA 整页重建通常几百毫秒就回来了;给 1 秒,足够而不用让调用方干等
      return 1_000;
    default:
      return 0;
    }
  }

  /**
   * 网络错误页失败的统一措辞
   *
   * <p>
   * 把 {@code netError} 拼成 {@link #code} 认得的形态({@code NETWORK_ERROR} 哨兵 + {@code net::ERR_xxx}),
   * 再交给 {@link #describe} —— 理由只有一份,改文案时不会两边漏。调用方(导航)只需要说
   * 「我探到了哪个错误码」,不必自己拼中文。
   */
  public static String describeNetworkError(String action, String netError) {
    return describe(action, NETWORK_ERROR + (netError == null ? "" : " net::" + netError));
  }

  public static String describe(String action, String message) {
    if (message != null && message.startsWith("[ELEMENT_OBSCURED]")) { return action + " 失败：" + message; }
    String code = code(message);
    String evidence = actionReason(message, null);
    if (evidence != null && (code.startsWith("ELEMENT_") || code.equals("AMBIGUOUS_LOCATOR") || code.equals("ACTION_TIMEOUT") || code.equals(ACTION_UNCERTAIN))) {
      return action + " 失败：[" + code + "] " + evidence;
    }
    String reason;
    switch (code) {
    case "ELEMENT_READ_ONLY":
      reason = "元素只读，请使用日期选择器或页面提供的控件";
      break;
    case "ELEMENT_DISABLED":
      reason = "元素已禁用";
      break;
    case "ELEMENT_OBSCURED":
      reason = "元素被遮挡，无法接收点击";
      break;
    case "ELEMENT_HIDDEN":
      reason = "元素当前不可见";
      break;
    case "ELEMENT_NOT_EDITABLE":
      reason = "元素不可编辑";
      break;
    case "STALE_ELEMENT":
      reason = "元素已脱离页面或索引失效，请重新获取页面状态";
      break;
    case "RATE_LIMITED":
      reason = "站点侧限流（例如「不允许重复提交，请稍候再试」）：等一会儿再试即可，不要连续重发";
      break;
    case "ACTION_TIMEOUT":
      reason = "等待元素可操作超时；不能据此确定元素不存在或快照过期";
      break;
    case EVAL_TIMEOUT:
      reason = "脚本在它的时间预算内没有结束（页内 Promise.race 兜底已生效）："
          + "**结果未知** —— 脚本可能仍在页面里继续执行、也可能已经改了一半状态，"
          + "所以不要直接重发（重发等于再执行一次）。"
          + "下一步：先用只读命令（get_browser_state / diff_dom_text）确认页面状态；"
          + "确实需要长时间运行时，调大 browser.eval.timeoutMs 或把脚本拆小";
      break;
    case COMMAND_TIMEOUT:
      reason = "命令在服务端的兜底预算内没有返回（通常是渲染进程卡死或 CDP 半死，页内定时器也跑不了）："
          + "**本次结果未知**，不要直接重发。"
          + "下一步：先 get_page_snapshot / get_browser_state 看这个任务还活着没有，"
          + "必要时 close + start 重建任务；服务端日志里有超时时的线程与命令名";
      break;
    case ELEMENT_NOT_FOUND:
      reason = "选择器在页面里**一个都没匹配到**（不是超时、也不是被遮挡）："
          + "先 get_element_count 复核数量，再检查选择器里的祖先/兄弟关系是不是写错了 —— "
          + "input 常常不是那个包装元素的子节点，而是它的兄弟";
      break;
    case PAGE_NAVIGATING:
      reason = "页面正在导航/重载，这一刻拿不到 DOM（主 frame 还是 null）："
          + "等它稳定下来再重发即可；只读命令服务端已经自己等过，动作类命令请先读页面状态确认没有生效";
      break;
    case NETWORK_ERROR:
      String netCode = netErrorFromMessage(message);
      boolean aborted = "ERR_ABORTED".equals(netCode);
      reason = "Chrome 压根没打开这个地址，页面停在他自己的**网络错误页**上"
          + (netCode == null ? "" : "（错误码 " + netCode + "）")
          + "："
          + (aborted
              ? "ERR_ABORTED 通常是这次导航被页面自己取消或替换掉了（例如点到了下载、站点主动跳走），"
                  + "不一定是网络不通 —— 先确认地址本身能不能打开，再决定要不要重发"
              : "这不是选择器写错，也不是「元素在、只是暂时不可点」—— 这一刻页面里根本没有内容可读。"
                  + "常见成因：本机代理 / VPN 的 TUN 网卡抖动或刚切节点、代理进程还没起来、断网重连。"
                  + "下一步：确认代理在跑，等一会儿（见 retryAfterMs）重发一次；"
                  + "**不要**停在这一页上找元素或换选择器");
      break;
    case ACTION_UNCERTAIN:
      reason = "执行器抛了未预期异常，**无法判断动作是否已经生效**；"
          + "直接重试可能造成重复下载 / 重复提交，请先用只读命令确认页面状态";
      break;
    case SPURIOUS_DISPATCH:
      reason = "底层对象已被释放，而这个异常是 Playwright 的事件分发投递过来的"
          + "（`response@` / `request@` 与本次命令往往毫不相干）：只读命令服务端已自动重试，"
          + "动作类命令则无法判断是否已经生效，请先用只读命令确认页面状态";
      break;
    default:
      reason = PlaywrightService.briefMessage(message);
    }
    return action + " 失败：[" + code + "] " + reason;
  }
}
