package nexus.io.ai.browser.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

/** Server-owned session only. Never use the X root property or a caller-supplied bus address. */
final class LinuxAccessibility {
  private static final Pattern LOCAL = Pattern.compile("unix:path=(/[a-zA-Z0-9_./-]+)(?:,guid=[0-9a-fA-F]{32})?");
  private final String runtime;
  private final String session;
  private final String atspi;

  private LinuxAccessibility(String runtime, String session, String atspi) {
    this.runtime = runtime;
    this.session = session;
    this.atspi = atspi;
  }

  static boolean localDisplay(String display) {
    return display != null && display.matches(":[0-9]{1,5}(\\.[0-9]{1,3})?");
  }

  // Only infer X11 from the environment when doing so won't override a Wayland session.
  static boolean shouldEnable(Boolean requested, boolean linux, boolean headless, BrowserChoice type,
      String display, Map<String, String> env) {
    if (Boolean.FALSE.equals(requested) || !linux || headless || type != BrowserChoice.CHROME) {
      return false;
    }
    if (display != null) {
      return localDisplay(display);
    }
    return env.getOrDefault("WAYLAND_DISPLAY", "").isBlank() && localDisplay(env.get("DISPLAY"));
  }

  static LinuxAccessibility resolve(Map<String, String> env) {
    try {
      int uid = (int) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
      String runtime = env.getOrDefault("XDG_RUNTIME_DIR", "/run/user/" + uid);
      Path dir = Path.of(runtime);
      if (!dir.isAbsolute() || !owned(dir, uid, 0040700, 0170777)) {
        throw new IOException();
      }
      String session = env.getOrDefault("DBUS_SESSION_BUS_ADDRESS", "unix:path=" + runtime + "/bus");
      requireSocket(session, uid);
      String address = call(session, "org.a11y.Bus", "/org/a11y/bus", "org.a11y.Bus", "GetAddress").getString(0);
      requireSocket(address, uid);
      return new LinuxAccessibility(runtime, session, address);
    } catch (IOException | RuntimeException failure) {
      throw new IllegalStateException("accessibility unavailable: check the local user runtime, session bus, busctl and org.a11y.Bus");
    }
  }

  private static boolean owned(Path path, int uid, int mode, int mask) throws IOException {
    Map<String, Object> attrs = Files.readAttributes(path, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS);
    return (int) attrs.get("uid") == uid && ((int) attrs.get("mode") & mask) == mode;
  }

  private static void requireSocket(String address, int uid) throws IOException {
    Matcher match = LOCAL.matcher(address);
    if (!match.matches() || !owned(Path.of(match.group(1)), uid, 0140000, 0170000)) {
      throw new IOException();
    }
  }

  void configure(ProcessBuilder chrome) {
    chrome.command().add("--ozone-platform=x11");
    chrome.command().add("--force-renderer-accessibility");
    Map<String, String> env = chrome.environment();
    env.put("XDG_RUNTIME_DIR", runtime);
    env.put("DBUS_SESSION_BUS_ADDRESS", session);
    env.put("AT_SPI_BUS_ADDRESS", atspi);
    env.remove("NO_AT_BRIDGE");
  }

  // A CDP endpoint alone doesn't prove that this process joined the selected registry.
  void requireRegistered(Process chrome) {
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
      while (chrome.isAlive() && System.nanoTime() < deadline) {
        JSONArray apps = call(atspi, "org.a11y.atspi.Registry", "/org/a11y/atspi/accessible/root",
            "org.a11y.atspi.Accessible", "GetChildren").getJSONArray(0);
        JSONArray peers = JSON.parseArray(busctl(atspi, "--unique", "list"));
        for (int i = 0; i < peers.size(); i++) {
          JSONObject peer = peers.getJSONObject(i);
          if (peer.getLongValue("pid") == chrome.pid()) {
            for (int j = 0; j < apps.size(); j++) {
              if (apps.getJSONArray(j).getString(0).equals(peer.getString("name"))) {
                return;
              }
            }
          }
        }
        Thread.sleep(200);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (IOException | RuntimeException failure) {
      throw new IllegalStateException("accessibility unavailable: cannot verify the local AT-SPI registry with busctl");
    }
    throw new IllegalStateException("Chrome did not register with AT-SPI; check desktop accessibility and the selected X11 display");
  }

  private static JSONArray call(String address, String dest, String path, String iface, String method) throws IOException {
    return JSON.parseObject(busctl(address, "call", dest, path, iface, method)).getJSONArray("data");
  }

  private static byte[] busctl(String address, String... args) throws IOException {
    List<String> command = new ArrayList<>(List.of("/usr/bin/busctl", "--json=short", "--timeout=2s", "--address=" + address));
    command.addAll(List.of(args));
    Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try {
      FutureTask<byte[]> read = new FutureTask<>(() -> process.getInputStream().readNBytes(256 * 1024));
      Thread.startVirtualThread(read);
      if (process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0) {
        return read.get(1, TimeUnit.SECONDS);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (Exception failure) {
      // Do not relay bus output, command lines or addresses to clients.
    } finally {
      process.destroyForcibly();
    }
    throw new IOException();
  }
}
