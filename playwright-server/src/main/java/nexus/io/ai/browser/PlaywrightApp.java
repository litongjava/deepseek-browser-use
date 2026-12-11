package nexus.io.ai.browser;

import nexus.io.ai.browser.config.PlaywrightAppConfig;
import nexus.io.ai.browser.script.ScriptVM;
import nexus.io.tio.boot.TioApplication;
import nexus.io.tio.utils.environment.EnvUtils;

public class PlaywrightApp {

  public static void main(String[] args) {
    configureListener(args);
    ScriptVM.prime();
    TioApplication.run(PlaywrightApp.class, new PlaywrightAppConfig(), args);
  }

  static void configureListener(String[] args) {
    // With some framework versions a home .env masks packaged app.properties.
    // Resolve operator settings first, then supply safe defaults before the socket opens.
    EnvUtils.load(args);
    String address = EnvUtils.get("server.address");
    if (address == null || address.isBlank()) {
      EnvUtils.set("server.address", "127.0.0.1");
    }
    if (EnvUtils.get("server.port") == null) {
      EnvUtils.set("server.port", "10049");
    }
  }
}
