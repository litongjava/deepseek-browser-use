package nexus.io.ai.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import nexus.io.tio.utils.environment.EnvUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ListenerDefaultsTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();

  @Test public void homeConfigDoesNotRemoveLoopbackDefault() throws Exception {
    check("127.0.0.1:10049");
  }

  @Test public void explicitListenerSettingsSurvive() throws Exception {
    check("0.0.0.0:12345", "--server.address=0.0.0.0", "--server.port=12345");
  }

  private void check(String expected, String... args) throws Exception {
    // EnvUtils configuration is process-wide and initialized only once.
    Path home = temporary.newFolder().toPath();
    Files.writeString(home.resolve(".env"), "unrelated.setting=true\n");
    List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Duser.home=" + home, "-cp", System.getProperty("java.class.path"), ListenerDefaultsTest.class.getName()));
    cmd.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(cmd).directory(home.toFile()).redirectErrorStream(true);
    for (String key : List.of("server.address", "server.port", "SERVER_ADDRESS", "SERVER_PORT")) {
      builder.environment().remove(key);
    }
    Process child = builder.start();
    try {
      assertTrue("listener probe did not finish", child.waitFor(15, TimeUnit.SECONDS));
      String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(output, 0, child.exitValue());
      assertTrue(output, output.lines().anyMatch(expected::equals));
    } finally {
      child.destroyForcibly();
    }
  }

  public static void main(String[] args) {
    PlaywrightApp.configureListener(args);
    System.out.println(EnvUtils.get("server.address") + ":" + EnvUtils.get("server.port"));
  }
}
