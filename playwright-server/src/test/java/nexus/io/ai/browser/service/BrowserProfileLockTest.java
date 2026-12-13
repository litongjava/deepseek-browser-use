package nexus.io.ai.browser.service;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.Assert.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BrowserProfileLockTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();

  private Path profile() throws IOException {
    Path root = temporary.newFolder().toPath();
    Files.writeString(Files.createDirectory(root.resolve("Default")).resolve("Preferences"), "private-data");
    return root;
  }

  private static String localHost() throws IOException {
    Assume.assumeTrue("Linux".equals(System.getProperty("os.name")));
    return Files.readString(Path.of("/proc/sys/kernel/hostname")).strip();
  }

  private static long exitedPid() throws Exception {
    Process child = new ProcessBuilder("/bin/true").start();
    assertEquals(0, child.waitFor());
    assertTrue(Files.notExists(Path.of("/proc", Long.toString(child.pid())), NOFOLLOW_LINKS));
    return child.pid();
  }

  private static void singletonLinks(Path root, String target) throws IOException {
    Files.createSymbolicLink(root.resolve("SingletonLock"), Path.of(target));
    Files.createSymbolicLink(root.resolve("SingletonCookie"), Path.of("76859876"));
    Files.createSymbolicLink(root.resolve("SingletonSocket"), root.resolve("private-socket").toAbsolutePath());
  }

  private static Map<Path, List<Object>> snapshot(Path root) throws IOException {
    Map<Path, List<Object>> entries = new HashMap<>();
    try (Stream<Path> paths = Files.walk(root)) {
      for (Path path : paths.toList()) {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        String value = attributes.isSymbolicLink() ? Files.readSymbolicLink(path).toString()
            : attributes.isRegularFile() ? Files.readString(path) : "directory";
        entries.put(path, List.of(String.valueOf(attributes.fileKey()), attributes.lastModifiedTime(), value));
      }
    }
    return entries;
  }

  private static void rejected(Path root, String... expected) throws IOException {
    Map<Path, List<Object>> before = snapshot(root);
    try {
      BrowserProfileService.requireIdle(root);
      fail("Lock marker accepted");
    } catch (IllegalStateException e) {
      String message = e.getMessage();
      assertEquals("ACTION_FAILED", ActionError.code(message));
      assertNull(e.getCause());
      for (String part : expected) {
        assertTrue(part, message.contains(part));
      }
      assertFalse(message.matches(".*[0-9/\\\\].*"));
      assertFalse(message.contains("private"));
    } finally {
      assertEquals(before, snapshot(root));
    }
  }

  @Test public void localPidDoesNotProveBrowserOwnership() throws Exception {
    Path root = profile();
    singletonLinks(root, localHost() + "-" + ProcessHandle.current().pid());
    rejected(root, "SingletonLock", "SingletonCookie", "SingletonSocket", "possibly in use", "reused", "Close");
  }

  @Test public void exitedLocalPidOnlySuggestsStaleMarkers() throws Exception {
    Path root = profile();
    singletonLinks(root, localHost() + "-" + exitedPid());
    rejected(root, "SingletonLock", "SingletonCookie", "SingletonSocket", "possibly stale", "Verify");
  }

  @Test public void loneDanglingLockHasInsufficientEvidence() throws Exception {
    Path root = profile();
    Files.createSymbolicLink(root.resolve("SingletonLock"), Path.of(localHost() + "-" + exitedPid()));
    rejected(root, "SingletonLock", "unknown", "another profile");
  }

  @Test public void foreignHostAndMalformedTargetsStayUnknown() throws Exception {
    String host = localHost();
    long pid = ProcessHandle.current().pid();
    for (String target : List.of("private-" + host + "-" + pid, "../" + host + "-" + pid, "private-data",
        host + "-0", host + "-+" + pid, host + "-99999999999999999999")) {
      Path root = profile();
      singletonLinks(root, target);
      rejected(root, "SingletonLock", "unknown", "another profile");
    }
  }

  @Test public void regularMarkersStillBlockWithoutReadingTheirContents() throws Exception {
    for (String name : List.of("SingletonLock", "SingletonCookie", "SingletonSocket", "lockfile")) {
      Path root = profile();
      Files.writeString(root.resolve(name), "private-data");
      rejected(root, name, "unknown", "another profile");
    }
  }

  @Test public void conflictingMarkersDoNotImplyAStaleLock() throws Exception {
    Path root = profile();
    singletonLinks(root, localHost() + "-" + exitedPid());
    Files.writeString(root.resolve("lockfile"), "private-data");
    rejected(root, "SingletonLock", "lockfile", "unknown");
  }

  @Test public void inaccessibleMarkersFailClosed() throws Exception {
    Path root = profile();
    Assume.assumeTrue("Linux".equals(System.getProperty("os.name")));
    Files.writeString(root.resolve("SingletonLock"), "private-data");
    Map<Path, List<Object>> before = snapshot(root);
    Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(root);
    try {
      Files.setPosixFilePermissions(root, Set.of());
      Assume.assumeFalse(Files.isExecutable(root));
      BrowserProfileService.requireIdle(root);
      fail("Inaccessible markers accepted");
    } catch (IllegalStateException e) {
      assertTrue(e.getMessage().contains("SingletonLock"));
      assertTrue(e.getMessage().contains("permissions"));
      assertFalse(e.getMessage().contains(root.toString()));
      assertNull(e.getCause());
    } finally {
      Files.setPosixFilePermissions(root, permissions);
      assertEquals(before, snapshot(root));
    }
  }

  @Test public void markerFreeProfilePassesUnchanged() throws Exception {
    Assume.assumeTrue("Linux".equals(System.getProperty("os.name")));
    Path root = profile();
    Map<Path, List<Object>> before = snapshot(root);
    String enabled = System.getProperty(ChromeBrowser.KEY_ENABLED);
    try {
      System.setProperty(ChromeBrowser.KEY_ENABLED, "false");
      ChromeBrowser.resetForTests();
      BrowserProfileService.requireIdle(root);
    } finally {
      if (enabled == null) {
        System.clearProperty(ChromeBrowser.KEY_ENABLED);
      } else {
        System.setProperty(ChromeBrowser.KEY_ENABLED, enabled);
      }
      ChromeBrowser.resetForTests();
      assertEquals(before, snapshot(root));
    }
  }
}
