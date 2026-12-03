package nexus.io.ai.browser.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.microsoft.playwright.impl.driver.Driver;
import com.jfinal.kit.Kv;

import lombok.extern.slf4j.Slf4j;

/**
 * Compatibility helpers for attaching to external Chromium/Android WebView CDP endpoints.
 */
@Slf4j
final class PlaywrightDriverCompat {

  private static final String UNSUPPORTED_CONTEXT_MARKER = "Browser context management is not supported";

  // Matches CRBrowserContext._initialize()'s Browser.setDownloadBehavior call inside crBrowser.js.
  private static final Pattern SET_DOWNLOAD_BEHAVIOR_PATTERN = Pattern.compile(
      "(promises\\.push\\(this\\._browser\\._session\\.send\\(\"Browser\\.setDownloadBehavior\",\\s*\\{[\\s\\S]*?\\}\\)\\s*)(\\);)");

  private PlaywrightDriverCompat() {
  }

  /**
   * Ensures the Playwright Node driver is extracted and patched so Android WebView CDP endpoints
   * (which reject Browser.setDownloadBehavior with "Browser context management is not supported")
   * do not abort connectOverCDP. Desktop Chromium behavior is unaffected.
   */
  static void ensureWebViewCompatDriver() {
    try {
      Driver driver = Driver.ensureDriverInstalled(Collections.emptyMap(), false);
      if (driver == null || driver.driverDir() == null) {
        return;
      }
      Path crBrowserJs = driver.driverDir()
          .resolve("package")
          .resolve("lib")
          .resolve("server")
          .resolve("chromium")
          .resolve("crBrowser.js");
      if (!Files.isRegularFile(crBrowserJs)) {
        log.debug("Playwright crBrowser.js not found at {}, skipping WebView compat patch", crBrowserJs);
        return;
      }
      patchCrBrowserFile(crBrowserJs);
    } catch (Exception e) {
      log.warn("Failed to apply Android WebView compat patch to Playwright driver: {}", e.getMessage());
    }
  }

  static boolean patchCrBrowserFile(Path crBrowserJs) throws IOException {
    String original = Files.readString(crBrowserJs, StandardCharsets.UTF_8);
    String patched = patchCrBrowserSource(original);
    if (patched.equals(original)) {
      return false;
    }
    Files.writeString(crBrowserJs, patched, StandardCharsets.UTF_8);
    log.info("Patched Playwright driver crBrowser.js for Android WebView CDP compatibility: {}", crBrowserJs);
    return true;
  }

  /**
   * Wraps Browser.setDownloadBehavior in CRBrowserContext._initialize() with a targeted catch
   * that ignores only "Browser context management is not supported". Idempotent.
   */
  static String patchCrBrowserSource(String source) {
    if (source == null || source.contains(UNSUPPORTED_CONTEXT_MARKER)) {
      return source;
    }
    Matcher matcher = SET_DOWNLOAD_BEHAVIOR_PATTERN.matcher(source);
    if (!matcher.find()) {
      return source;
    }
    String replacement = Matcher.quoteReplacement(matcher.group(1)
        + ".catch((e) => { if (!String(e && e.message || e).includes(\""
        + UNSUPPORTED_CONTEXT_MARKER
        + "\")) throw e; })"
        + matcher.group(2));
    return matcher.replaceFirst(replacement);
  }

  /**
   * Lists targets via HTTP /json/list without establishing a full Playwright connectOverCDP session.
   * Returns null if endpoint is not HTTP(S) or /json/list cannot be parsed, allowing callers to fall back.
   */
  static List<Kv> listTargetsOverHttp(String endpoint, int timeoutMs) {
    if (endpoint == null) {
      return null;
    }
    String trimmed = endpoint.trim();
    if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
      return null;
    }
    String base = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    String listUrl = base + "/json/list";
    try {
      HttpClient client = HttpClient.newBuilder()
          .connectTimeout(Duration.ofMillis(timeoutMs))
          .build();
      HttpRequest request = HttpRequest.newBuilder(URI.create(listUrl))
          .timeout(Duration.ofMillis(timeoutMs))
          .GET()
          .build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        return null;
      }
      JSONArray array = JSON.parseArray(response.body());
      if (array == null) {
        return null;
      }
      List<Kv> pages = new ArrayList<>();
      List<Kv> all = new ArrayList<>();
      for (int i = 0; i < array.size(); i++) {
        JSONObject item = array.getJSONObject(i);
        if (item == null) {
          continue;
        }
        String id = item.getString("id");
        if (id == null || id.isBlank()) {
          continue;
        }
        String type = item.getString("type");
        String url = item.getString("url");
        String title = item.getString("title");
        Kv entry = Kv.by("targetId", id)
            .set("url", url == null ? "" : url)
            .set("type", type == null ? "" : type)
            .set("title", title == null ? "" : title);
        all.add(entry);
        if ("page".equals(type)) {
          pages.add(entry);
        }
      }
      return pages.isEmpty() ? all : pages;
    } catch (Exception e) {
      log.debug("Lightweight /json/list probe failed for {}: {}", listUrl, e.getMessage());
      return null;
    }
  }
}
