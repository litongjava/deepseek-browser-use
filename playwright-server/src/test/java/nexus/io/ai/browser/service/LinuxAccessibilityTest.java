package nexus.io.ai.browser.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.Test;

public class LinuxAccessibilityTest {
  @Test
  public void defaultsToLocalHeadedChromeWithExplicitOrInheritedX11() {
    Map<String, String> x11 = Map.of("DISPLAY", ":77.0");
    assertTrue(LinuxAccessibility.shouldEnable(null, true, false, BrowserChoice.CHROME, ":1", Map.of()));
    assertTrue(LinuxAccessibility.shouldEnable(null, true, false, BrowserChoice.CHROME, null, x11));
    assertFalse(LinuxAccessibility.shouldEnable(false, true, false, BrowserChoice.CHROME, ":1", x11));
    assertFalse(LinuxAccessibility.shouldEnable(null, true, false, BrowserChoice.CHROME, "host:0", x11));
    assertFalse(LinuxAccessibility.shouldEnable(null, true, false, BrowserChoice.CHROME, null, Map.of()));
    assertFalse(LinuxAccessibility.shouldEnable(null, true, false, BrowserChoice.CHROME, null,
        Map.of("DISPLAY", ":0", "WAYLAND_DISPLAY", "wayland-0")));
    assertFalse(LinuxAccessibility.shouldEnable(null, true, true, BrowserChoice.CHROME, null, x11));
    assertFalse(LinuxAccessibility.shouldEnable(null, false, false, BrowserChoice.CHROME, null, x11));
    for (BrowserChoice other : new BrowserChoice[] {BrowserChoice.CHROMIUM, BrowserChoice.EDGE, BrowserChoice.FIREFOX}) {
      assertFalse(LinuxAccessibility.shouldEnable(null, true, false, other, ":1", x11));
    }
  }

  @Test
  public void rejectsRemoteHeadlessAndOtherBrowsersBeforeLaunch() {
    reject(false, "chrome", "host:0");
    reject(false, "chrome", null);
    reject(true, "chrome", ":77");
    reject(false, "edge", ":77");
  }

  private void reject(boolean headless, String browser, String display) {
    try {
      new PlaywrightService().start(null, headless, browser, null, null, null, display, false, true);
      fail("Unexpected launch");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("accessibility"));
    }
  }

  @Test
  public void missingAndUntrustedBusesFailClosedWithoutEchoingAddresses() throws Exception {
    assumeTrue(System.getProperty("os.name").equals("Linux"));
    Path runtime = Files.createTempDirectory("private-runtime");
    try {
      for (String address : new String[] {"unix:path=" + runtime + "/missing", "tcp:host=invalid", "autolaunch:",
          "unix:path=" + runtime + ";tcp:host=invalid", "unix:path=" + runtime}) {
        try {
          LinuxAccessibility.resolve(Map.of("XDG_RUNTIME_DIR", runtime.toString(), "DBUS_SESSION_BUS_ADDRESS", address));
          fail("Unexpected bus");
        } catch (IllegalStateException expected) {
          assertFalse(expected.getMessage().contains(address));
          assertTrue(expected.getMessage().contains("org.a11y.Bus"));
        }
      }
    } finally {
      Files.delete(runtime);
    }
  }
}
