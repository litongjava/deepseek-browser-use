package nexus.io.ai.browser.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import nexus.io.ai.browser.model.CloneProfileRequest;

public class LinuxChromeSingletonTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();
  private final BrowserProfileService profiles = new BrowserProfileService();
  private String oldRoot;
  private Path root;
  private Path lock;
  private String host;
  private String dead;

  @Before public void setup() throws Exception {
    oldRoot = System.getProperty("browser.profiles.dir");
    assumeTrue(PlaywrightService.isLinux());
    Path named = temp.newFolder("named").toPath();
    System.setProperty("browser.profiles.dir", named.toString());
    root = Files.createTempDirectory(named, "test");
    Files.createDirectory(root.resolve("Default"));
    host = Files.readString(Path.of("/proc/sys/kernel/hostname")).strip();
    Process child = new ProcessBuilder("/bin/true").start();
    assertEquals(0, child.waitFor());
    dead = host + "-" + child.pid();
    lock = Files.createSymbolicLink(root.resolve("SingletonLock"), Path.of(dead));
  }

  @After public void restore() {
    if (oldRoot == null) {
      System.clearProperty("browser.profiles.dir");
    } else {
      System.setProperty("browser.profiles.dir", oldRoot);
    }
  }

  private void refused(Runnable action) {
    try {
      action.run();
      fail("Expected lock rejection");
    } catch (IllegalStateException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().contains("lock marker"));
    }
  }

  @Test public void onlyManagedLaunchCanRelyOnNativeRecovery() throws Exception {
    String name = root.getFileName().toString();
    BrowserProfileService.requireIdle(root, true);
    assertTrue(profiles.listProfiles().stream().anyMatch(p -> name.equals(p.name()) && p.selectable()));
    refused(() -> BrowserProfileService.requireIdle(root, false));
    refused(() -> profiles.deleteProfile(name));
    refused(() -> profiles.cloneProfile(new CloneProfileRequest("copy", root.toString(), "Default")));
    assertEquals(Path.of(dead), Files.readSymbolicLink(lock));
    assertFalse(Files.exists(root.resolveSibling("copy")));
  }

  @Test public void liveForeignMalformedAndReplacedLocksBlockLaunch() throws Exception {
    for (String value : new String[] {host + "-" + ProcessHandle.current().pid(), "other-" + dead,
        host + "-0", host + "--1", host + "-bad", "/tmp/" + dead}) {
      Files.delete(lock);
      Files.createSymbolicLink(lock, Path.of(value));
      refused(() -> BrowserProfileService.requireIdle(root, true));
      assertEquals(Path.of(value), Files.readSymbolicLink(lock));
    }
    Files.delete(lock);
    Files.writeString(lock, dead);
    refused(() -> BrowserProfileService.requireIdle(root, true));
    assertEquals(dead, Files.readString(lock));
  }

  @Test public void otherFilesAndIncompleteMarkersAreNotRemoved() throws Exception {
    for (String marker : new String[] {"SingletonCookie", "SingletonSocket", "lockfile"}) {
      Path file = Files.writeString(root.resolve(marker), "keep");
      refused(() -> BrowserProfileService.requireIdle(root, true));
      assertEquals("keep", Files.readString(file));
      Files.delete(file);
    }
    Files.createSymbolicLink(root.resolve("SingletonCookie"), Path.of("12"));
    refused(() -> BrowserProfileService.requireIdle(root, true));
    Files.delete(lock);
    refused(() -> BrowserProfileService.requireIdle(root, true));
  }

  @Test public void boundSocketBlocksRecoveryUntilItClosesAndCookiesAgree() throws Exception {
    Path dir = temp.newFolder("com.google.Chrome.Abc123").toPath();
    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    Path socket = dir.resolve("SingletonSocket");
    Files.createSymbolicLink(root.resolve("SingletonSocket"), socket);
    Files.createSymbolicLink(root.resolve("SingletonCookie"), Path.of("123"));
    Path cookie = Files.createSymbolicLink(dir.resolve("SingletonCookie"), Path.of("123"));
    try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      server.bind(UnixDomainSocketAddress.of(socket));
      refused(() -> BrowserProfileService.requireIdle(root, true));
    }
    BrowserProfileService.requireIdle(root, true);
    assertEquals(socket, Files.readSymbolicLink(root.resolve("SingletonSocket")));
    assertTrue(Files.exists(socket));
    Files.delete(cookie);
    Files.createSymbolicLink(cookie, Path.of("124"));
    refused(() -> BrowserProfileService.requireIdle(root, true));
  }
}
