package nexus.io.ai.browser.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;

import nexus.io.model.body.RespBodyVo;

/**
 * A headed browser on an X display beside a headless one, on the same service.
 *
 * <p>Headless mode and the display are fixed when a browser launches, so a headed start next to a
 * running headless browser used to be refused and needed a second service port. Needs the local
 * Chrome and the X display {@code :1} (a VNC session); skipped without them.
 */
public class SideBrowserTest {

  private static final String DISPLAY = ":1";
  private static PlaywrightService service;
  private static ActionService actions;
  private static Path profileDir;

  @BeforeClass
  public static void start() throws Exception {
    profileDir = Files.createTempDirectory("browser-use-side-profile");
    System.setProperty(ChromeBrowser.KEY_PROFILE_DIR, profileDir.toString());
    ChromeBrowser.resetForTests();
    service = new PlaywrightService();
    actions = new ActionService(service);
  }

  @AfterClass
  public static void stop() throws Exception {
    if (service != null) {
      service.shutdown();
    }
    System.clearProperty(ChromeBrowser.KEY_PROFILE_DIR);
    ChromeBrowser.resetForTests();
    for (Path dir : List.of(profileDir, profileDir.resolveSibling(profileDir.getFileName() + "-display-1"))) {
      if (dir != null && Files.exists(dir)) {
        try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
          for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
            Files.deleteIfExists(path);
          }
        }
      }
    }
  }

  @Test
  public void keysAndProfilesTellBrowsersApart() {
    assertEquals("headless", PlaywrightService.browserKey(true, ":1"));
    assertEquals("display::1", PlaywrightService.browserKey(false, ":1"));
    Path side = PlaywrightService.sideProfileDir("display::1");
    assertEquals(profileDir.getFileName() + "-display-1", side.getFileName().toString());
    assertEquals(profileDir.toAbsolutePath().getParent(), side.getParent());
  }

  @Test
  public void unknownSideBrowserLocksAreNotDeleted() throws Exception {
    Path dir = Files.createTempDirectory("browser-use-side-lock");
    try {
      Files.createSymbolicLink(dir.resolve("SingletonLock"), Path.of("dsb-test-host-999999999"));
      Files.createSymbolicLink(dir.resolve("SingletonCookie"), Path.of("1"));
      try {
        BrowserProfileService.requireIdle(dir, true);
        org.junit.Assert.fail("A foreign lock must block a side browser launch");
      } catch (IllegalStateException expected) {
        assertTrue(expected.getMessage().contains("lock marker"));
      }
      assertEquals(Path.of("dsb-test-host-999999999"), Files.readSymbolicLink(dir.resolve("SingletonLock")));
      assertEquals(Path.of("1"), Files.readSymbolicLink(dir.resolve("SingletonCookie")));
    } finally {
      try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
        for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  @Test
  public void anotherProfileOpensBesideTheRunningBrowser() throws Exception {
    assumeTrue("needs the local Chrome", ChromeBrowser.executablePath() != null);
    Path named = Files.createTempDirectory("browser-use-named");
    Files.createDirectories(named.resolve("work").resolve("Default"));
    System.setProperty("browser.profiles.dir", named.toString());
    try {
      long main = service.start(911L, true);
      JSONObject work = new JSONObject();
      work.put("profile", "work");
      work.put("headless", true);
      // A task changes its profile by closing itself; the other task and its browser stay.
      assertTrue(service.start(912L, true) == 912L);
      assertTrue(service.close(912L, false).isOk());
      RespBodyVo started = actions.execute(912L, "start", work);
      assertTrue(started.getMsg(), started.isOk());
      assertEquals("work", service.browserInfo(912L).get("profile"));
      assertNotSame(service.browserInfo(main).get("profileDir"), service.browserInfo(912L).get("profileDir"));

      RespBodyVo joined = actions.execute(913L, "start", work);
      assertTrue(joined.getMsg(), joined.isOk());
      assertEquals(1, PlaywrightService.SIDE_BROWSERS.size());

      // One Chrome owns a user data directory, so it cannot be shown in a second way.
      JSONObject shown = new JSONObject();
      shown.put("profile", "work");
      shown.put("headless", false);
      RespBodyVo refused = actions.execute(914L, "start", shown);
      assertFalse(refused.isOk());
      assertTrue(refused.getMsg(), refused.getMsg().contains("already open"));

      assertFalse(service.close(912L, true).isOk());
      assertTrue(service.close(913L, false).isOk());
      assertTrue(service.close(912L, true).isOk());
      assertTrue(PlaywrightService.SIDE_BROWSERS.isEmpty());
      JSONObject script = new JSONObject();
      script.put("body", "document.readyState");
      RespBodyVo still = actions.execute(main, "execute_js", script);
      assertTrue(still.getMsg(), still.isOk());
      assertTrue(service.close(main, true).isOk());
    } finally {
      System.clearProperty("browser.profiles.dir");
      try (java.util.stream.Stream<Path> paths = Files.walk(named)) {
        for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  @Test
  public void headedTaskOnADisplayRunsBesideAHeadlessOne() {
    assumeTrue("needs the X display " + DISPLAY, Files.exists(Path.of("/tmp/.X11-unix/X1")));
    assumeTrue("needs the local Chrome", ChromeBrowser.executablePath() != null);
    long headless = service.start(901L, true);
    JSONObject headed = new JSONObject();
    headed.put("display", DISPLAY);
    headed.put("headless", false);
    RespBodyVo started = actions.execute(902L, "start", headed);
    assertTrue(started.getMsg(), started.isOk());

    Kv quiet = service.browserInfo(headless);
    Kv shown = service.browserInfo(902L);
    assertEquals(Boolean.TRUE, quiet.get("headless"));
    assertEquals(Boolean.FALSE, shown.get("headless"));
    assertEquals(DISPLAY, shown.get("display"));
    assertNotSame(quiet.get("profileDir"), shown.get("profileDir"));

    Kv listed = (Kv) service.listTasks().getData();
    List<?> sides = (List<?>) listed.get("sideBrowsers");
    assertEquals(1, sides.size());
    assertEquals("display::1", ((Kv) sides.get(0)).get("key"));

    // Both work independently.
    for (long id : new long[] { headless, 902L }) {
      JSONObject script = new JSONObject();
      script.put("body", "1 + " + id);
      RespBodyVo result = actions.execute(id, "execute_js", script);
      assertTrue(result.getMsg(), result.isOk());
    }

    // A second headed start on the same display joins the side browser.
    RespBodyVo joined = actions.execute(903L, "start", headed);
    assertTrue(joined.getMsg(), joined.isOk());
    assertEquals(shown.get("profileDir"), service.browserInfo(903L).get("profileDir"));

    // closeBrowser refuses while another task shares the side browser, then closes only it.
    assertFalse(service.close(902L, true).isOk());
    assertTrue(service.close(903L, false).isOk());
    RespBodyVo closed = service.close(902L, true);
    assertTrue(closed.getMsg(), closed.isOk());
    assertTrue(PlaywrightService.SIDE_BROWSERS.isEmpty());

    // The headless task is untouched.
    JSONObject script = new JSONObject();
    script.put("body", "document.readyState");
    RespBodyVo still = actions.execute(headless, "execute_js", script);
    assertTrue(still.getMsg(), still.isOk());
    assertNotNull(service.browserInfo(headless));
    assertTrue(service.close(headless, false).isOk());
  }
}
