package nexus.io.ai.browser.service;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Stream;

/** Read-only preflight. Only Chrome's ProcessSingleton may replace a stale lock at launch. */
final class LinuxChromeSingleton {
  private static final Set<String> LOCAL_FS = Set.of("ext2", "ext3", "ext4", "xfs", "btrfs", "tmpfs", "overlay", "f2fs", "zfs");

  private LinuxChromeSingleton() {
  }

  static boolean reclaimable(Path root) {
    if (!PlaywrightService.isLinux() || !Files.notExists(root.resolve("lockfile"), NOFOLLOW_LINKS)) {
      return false;
    }
    try {
      BrowserProfileService.requireDirectory(root);
      int uid = (int) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
      if (!LOCAL_FS.contains(Files.getFileStore(root).type()) || !ownedDirectory(root, uid)) {
        return false;
      }
      Path lock = root.resolve("SingletonLock");
      String owner = link(lock, uid);
      String host = Files.readString(Path.of("/proc/sys/kernel/hostname")).strip();
      if (host.isEmpty() || !owner.startsWith(host + "-")) {
        return false;
      }
      String pid = owner.substring(host.length() + 1);
      if (!pid.matches("[1-9][0-9]{0,6}") || ProcessHandle.of(Long.parseLong(pid)).isPresent()
          || !Files.notExists(Path.of("/proc", pid))) {
        return false;
      }
      return inactiveSocket(root, uid) && owner.equals(link(lock, uid));
    } catch (IOException | RuntimeException uncertain) {
      // Missing ownership, process or socket evidence is not permission to take over.
      return false;
    }
  }

  private static boolean ownedDirectory(Path dir, int uid) throws IOException {
    return Files.isDirectory(dir, NOFOLLOW_LINKS) && (int) Files.getAttribute(dir, "unix:uid", NOFOLLOW_LINKS) == uid
        && ((int) Files.getAttribute(dir, "unix:mode", NOFOLLOW_LINKS) & 0022) == 0;
  }

  private static String link(Path path, int uid) throws IOException {
    if (!Files.isSymbolicLink(path) || (int) Files.getAttribute(path, "unix:uid", NOFOLLOW_LINKS) != uid) {
      throw new IOException("Unrecognized Chrome singleton marker");
    }
    return Files.readSymbolicLink(path).toString();
  }

  private static boolean inactiveSocket(Path root, int uid) throws IOException {
    Path socketLink = root.resolve("SingletonSocket");
    Path cookieLink = root.resolve("SingletonCookie");
    if (Files.notExists(socketLink, NOFOLLOW_LINKS) && Files.notExists(cookieLink, NOFOLLOW_LINKS)) {
      return true; // Chrome can exit just after acquiring the lock.
    }
    String cookie = link(cookieLink, uid);
    Path socket = Path.of(link(socketLink, uid));
    Path dir = socket.getParent();
    if (!cookie.matches("[0-9]{1,20}") || !socket.isAbsolute() || !socket.equals(socket.normalize())
        || !socket.endsWith("SingletonSocket") || dir == null || dir.getFileName() == null
        || !dir.getFileName().toString().matches("\\.?com\\.google\\.Chrome\\.[A-Za-z0-9]+")) {
      return false;
    }
    BrowserProfileService.rejectLinks(dir);
    if (Files.notExists(dir, NOFOLLOW_LINKS)) {
      return true; // The temporary directory may be gone after a reboot.
    }
    if (!ownedDirectory(dir, uid) || !cookie.equals(link(dir.resolve("SingletonCookie"), uid))) {
      return false;
    }
    if (Files.notExists(socket, NOFOLLOW_LINKS)) {
      return true;
    }
    if (((int) Files.getAttribute(socket, "unix:mode", NOFOLLOW_LINKS) & 0170000) != 0140000
        || (int) Files.getAttribute(socket, "unix:uid", NOFOLLOW_LINKS) != uid) {
      return false;
    }
    // Never send a probe to someone else's browser. Chrome performs the final socket handshake.
    try (Stream<String> sockets = Files.lines(Path.of("/proc/net/unix"))) {
      return sockets.noneMatch(line -> line.endsWith(" " + socket));
    }
  }
}
