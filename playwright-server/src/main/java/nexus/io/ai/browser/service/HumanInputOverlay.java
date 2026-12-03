package nexus.io.ai.browser.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import com.jfinal.kit.Kv;
import com.microsoft.playwright.Page;

import lombok.extern.slf4j.Slf4j;

/**
 * Injects a Shadow-DOM human-input overlay into the active page and wires a Playwright
 * binding so user submissions on the page feed directly back into {@code inst.humanRequests}
 * without cross-origin HTTP requests (works on both desktop Chrome and Android WebView).
 */
@Slf4j
final class HumanInputOverlay {

  static final String BINDING_NAME = "__dsbSubmitHumanInput";
  static final String OVERLAY_HOST_ID = "__dsb_human_input_overlay__";

  private static final Set<Page> BOUND_PAGES = Collections.newSetFromMap(new WeakHashMap<>());

  private static final String SHOW_OVERLAY_SCRIPT = """
      (cfg) => {
        const hostId = cfg.hostId;
        const existing = document.getElementById(hostId);
        if (existing) {
          existing.remove();
        }
        const host = document.createElement("div");
        host.id = hostId;
        host.setAttribute("data-dsb-request-id", cfg.requestId || "");
        host.style.cssText = "position:fixed;right:12px;bottom:12px;z-index:2147483647;max-width:min(380px,calc(100vw - 24px));font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;";
        const shadow = host.attachShadow({ mode: "open" });

        const style = document.createElement("style");
        style.textContent = `
          .card { background:#111827; color:#f9fafb; border:1px solid #374151; border-radius:12px;
                  box-shadow:0 10px 30px rgba(0,0,0,0.38); padding:12px 14px; font-size:13px; line-height:1.45; }
          .head { display:flex; align-items:center; justify-content:space-between; gap:8px; margin-bottom:8px; }
          .title { font-weight:600; font-size:13px; color:#93c5fd; }
          .meta { font-size:11px; color:#9ca3af; }
          .head-btns { display:flex; gap:6px; align-items:center; }
          .icon-btn { background:#1f2937; color:#d1d5db; border:1px solid #374151; border-radius:6px;
                      padding:2px 7px; font-size:11px; cursor:pointer; }
          .icon-btn:hover { background:#374151; }
          .prompt { white-space:pre-wrap; word-break:break-word; margin-bottom:8px; color:#f3f4f6; }
          .steps { margin:0 0 8px 16px; padding:0; color:#d1d5db; font-size:12px; }
          .input-row { display:flex; gap:6px; margin-bottom:8px; }
          input { flex:1; min-width:0; background:#1f2937; color:#f9fafb; border:1px solid #4b5563;
                  border-radius:8px; padding:7px 9px; font-size:13px; outline:none; }
          input:focus { border-color:#60a5fa; }
          .actions { display:flex; gap:6px; justify-content:flex-end; flex-wrap:wrap; }
          .btn { border:none; border-radius:8px; padding:6px 11px; font-size:12px; font-weight:500; cursor:pointer; }
          .btn-primary { background:#2563eb; color:#ffffff; }
          .btn-primary:hover { background:#1d4ed8; }
          .btn-secondary { background:#1f2937; color:#e5e7eb; border:1px solid #4b5563; }
          .btn-secondary:hover { background:#374151; }
          .status { margin-top:6px; font-size:11px; color:#86efac; display:none; }
          .collapsed .body { display:none; }
          .collapsed .head { margin-bottom:0; }
        `;
        shadow.appendChild(style);

        const card = document.createElement("div");
        card.className = "card";

        const head = document.createElement("div");
        head.className = "head";
        const titleWrap = document.createElement("div");
        const title = document.createElement("span");
        title.className = "title";
        title.textContent = "DSB 需要人工协助";
        const timer = document.createElement("span");
        timer.className = "meta";
        timer.style.marginLeft = "8px";
        titleWrap.appendChild(title);
        titleWrap.appendChild(timer);

        const headBtns = document.createElement("div");
        headBtns.className = "head-btns";
        const toggleBtn = document.createElement("button");
        toggleBtn.type = "button";
        toggleBtn.className = "icon-btn";
        toggleBtn.textContent = "收起";
        const closeBtn = document.createElement("button");
        closeBtn.type = "button";
        closeBtn.className = "icon-btn";
        closeBtn.textContent = "×";
        headBtns.appendChild(toggleBtn);
        headBtns.appendChild(closeBtn);
        head.appendChild(titleWrap);
        head.appendChild(headBtns);
        card.appendChild(head);

        const body = document.createElement("div");
        body.className = "body";

        if (cfg.prompt) {
          const promptEl = document.createElement("div");
          promptEl.className = "prompt";
          promptEl.textContent = cfg.prompt;
          body.appendChild(promptEl);
        }

        if (Array.isArray(cfg.steps) && cfg.steps.length > 0) {
          const ul = document.createElement("ol");
          ul.className = "steps";
          for (const s of cfg.steps) {
            const li = document.createElement("li");
            li.textContent = s;
            ul.appendChild(li);
          }
          body.appendChild(ul);
        }

        const inputRow = document.createElement("div");
        inputRow.className = "input-row";
        const input = document.createElement("input");
        input.type = "text";
        input.placeholder = "输入答复/验证码后点提交（或直接在页面操作）";
        inputRow.appendChild(input);
        body.appendChild(inputRow);

        const actions = document.createElement("div");
        actions.className = "actions";
        const doneBtn = document.createElement("button");
        doneBtn.type = "button";
        doneBtn.className = "btn btn-secondary";
        doneBtn.textContent = "我已在页面完成";
        const submitBtn = document.createElement("button");
        submitBtn.type = "button";
        submitBtn.className = "btn btn-primary";
        submitBtn.textContent = "提交";
        actions.appendChild(doneBtn);
        actions.appendChild(submitBtn);
        body.appendChild(actions);

        const statusEl = document.createElement("div");
        statusEl.className = "status";
        body.appendChild(statusEl);

        card.appendChild(body);
        shadow.appendChild(card);

        let intervalId = null;
        const cleanup = () => {
          if (intervalId !== null) {
            clearInterval(intervalId);
            intervalId = null;
          }
          host.remove();
        };

        const updateTimer = () => {
          if (!cfg.expiresAt) {
            return;
          }
          const leftSec = Math.max(0, Math.ceil((cfg.expiresAt - Date.now()) / 1000));
          timer.textContent = leftSec > 0 ? leftSec + "s" : "已超时";
          if (leftSec === 0 && intervalId !== null) {
            clearInterval(intervalId);
            intervalId = null;
          }
        };
        updateTimer();
        if (cfg.expiresAt) {
          intervalId = setInterval(updateTimer, 1000);
        }

        const sendAnswer = async (answer, action) => {
          submitBtn.disabled = true;
          doneBtn.disabled = true;
          try {
            const fn = window[cfg.bindingName];
            if (typeof fn === "function") {
              await fn(cfg.requestId, answer, action);
            }
            statusEl.textContent = "已反馈给智能体";
            statusEl.style.display = "block";
            setTimeout(cleanup, 600);
          } catch (err) {
            submitBtn.disabled = false;
            doneBtn.disabled = false;
            statusEl.style.color = "#fca5a5";
            statusEl.textContent = "提交失败: " + (err && err.message ? err.message : String(err));
            statusEl.style.display = "block";
          }
        };

        submitBtn.addEventListener("click", () => {
          const val = input.value.trim();
          sendAnswer(val || "completed_on_page", val ? "submit" : "done");
        });
        doneBtn.addEventListener("click", () => {
          const val = input.value.trim();
          sendAnswer(val || "completed_on_page", "done");
        });
        input.addEventListener("keydown", (e) => {
          if (e.key === "Enter") {
            e.preventDefault();
            submitBtn.click();
          }
        });
        toggleBtn.addEventListener("click", () => {
          const collapsed = card.classList.toggle("collapsed");
          toggleBtn.textContent = collapsed ? "展开" : "收起";
        });
        closeBtn.addEventListener("click", cleanup);

        (document.documentElement || document.body).appendChild(host);
        return true;
      }
      """;

  private static final String DISMISS_OVERLAY_SCRIPT = """
      (cfg) => {
        const el = document.getElementById(cfg.hostId);
        if (!el) {
          return false;
        }
        if (!cfg.requestId || el.getAttribute("data-dsb-request-id") === cfg.requestId) {
          el.remove();
          return true;
        }
        return false;
      }
      """;

  private HumanInputOverlay() {
  }

  /**
   * Ensures the Playwright binding is registered on {@code inst.page} and mounts the overlay card.
   * Returns true if the overlay was rendered on the page.
   */
  static boolean show(BrowserInstance inst, String requestId, String prompt, long expiresAt, List<Kv> steps) {
    if (inst == null || inst.page == null || inst.page.isClosed()) {
      return false;
    }
    try {
      ensureBinding(inst);
      Map<String, Object> cfg = buildShowConfig(requestId, prompt, expiresAt, steps);
      Object res = inst.page.evaluate(SHOW_OVERLAY_SCRIPT, cfg);
      return Boolean.TRUE.equals(res);
    } catch (Exception e) {
      log.warn("Failed to render human-input overlay on page: {}", e.getMessage());
      return false;
    }
  }

  /** Removes the overlay card for {@code requestId} (or any active card if requestId is null). */
  static void dismiss(Page page, String requestId) {
    if (page == null || page.isClosed()) {
      return;
    }
    try {
      Map<String, Object> cfg = new LinkedHashMap<>();
      cfg.put("hostId", OVERLAY_HOST_ID);
      cfg.put("requestId", requestId == null ? "" : requestId);
      page.evaluate(DISMISS_OVERLAY_SCRIPT, cfg);
    } catch (Exception e) {
      log.debug("Failed to dismiss human-input overlay: {}", e.getMessage());
    }
  }

  static Map<String, Object> buildShowConfig(String requestId, String prompt, long expiresAt, List<Kv> steps) {
    Map<String, Object> cfg = new LinkedHashMap<>();
    cfg.put("hostId", OVERLAY_HOST_ID);
    cfg.put("bindingName", BINDING_NAME);
    cfg.put("requestId", requestId == null ? "" : requestId);
    cfg.put("prompt", prompt == null ? "" : prompt);
    // Playwright Java page.evaluate rejects Long; pass epoch ms as Double.
    cfg.put("expiresAt", (double) expiresAt);
    List<String> stepPrompts = new ArrayList<>();
    if (steps != null) {
      for (Kv step : steps) {
        if (step != null && step.getStr("prompt") != null && !step.getStr("prompt").isBlank()) {
          stepPrompts.add(step.getStr("prompt"));
        }
      }
    }
    cfg.put("steps", stepPrompts);
    return cfg;
  }

  private static void ensureBinding(BrowserInstance inst) {
    Page page = inst.page;
    synchronized (BOUND_PAGES) {
      if (BOUND_PAGES.contains(page)) {
        return;
      }
    }
    try {
      page.exposeBinding(BINDING_NAME, (source, args) -> {
        String reqId = args.length > 0 && args[0] != null ? String.valueOf(args[0]) : "";
        String answer = args.length > 1 && args[1] != null ? String.valueOf(args[1]) : "";
        String action = args.length > 2 && args[2] != null ? String.valueOf(args[2]) : "submit";
        boolean recorded = recordOverlayAnswer(inst, reqId, answer, action);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", recorded);
        return result;
      });
    } catch (RuntimeException e) {
      String msg = e.getMessage();
      if (msg == null || !msg.contains("has been already registered")) {
        throw e;
      }
    }
    synchronized (BOUND_PAGES) {
      BOUND_PAGES.add(page);
    }
  }

  /**
   * Records a user submission from the page overlay directly into {@code inst.humanRequests}
   * without re-entering {@code withInstance}.
   */
  @SuppressWarnings("unchecked")
  static boolean recordOverlayAnswer(BrowserInstance inst, String requestId, String answer, String action) {
    if (inst == null || requestId == null || requestId.isBlank()) {
      return false;
    }
    Kv request = inst.humanRequests.get(requestId);
    if (request == null) {
      return false;
    }
    String value = (answer == null || answer.isBlank()) ? "completed_on_page" : answer;
    long now = System.currentTimeMillis();
    Object rawSteps = request.get("steps");
    if (rawSteps instanceof List<?> list && !list.isEmpty()) {
      for (Object item : list) {
        if (item instanceof Kv step && !"answered".equals(step.getStr("status"))) {
          step.set("answer", value).set("status", "answered").set("answeredAt", now);
        }
      }
    }
    request.set("answer", value)
        .set("status", "answered")
        .set("answeredAt", now)
        .set("answerSource", "page-overlay:" + (action == null ? "submit" : action));
    log.info("Received human input from page overlay: taskId={} requestId={} action={}", inst.id, requestId, action);
    return true;
  }
}
