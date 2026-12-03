package nexus.io.ai.browser.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.Test;

import com.jfinal.kit.Kv;
import com.sun.net.httpserver.HttpServer;

public class PlaywrightDriverCompatTest {

  private static final String SAMPLE_CR_BROWSER = """
        async _initialize() {
          const promises = [super._initialize()];
          if (this._browser.options.name !== "clank" && this._options.acceptDownloads !== "internal-browser-default") {
            promises.push(this._browser._session.send("Browser.setDownloadBehavior", {
              behavior: this._options.acceptDownloads === "accept" ? "allowAndName" : "deny",
              browserContextId: this._browserContextId,
              downloadPath: this._browser.options.downloadsPath,
              eventsEnabled: true
            }));
          }
          await Promise.all(promises);
        }
      """;

  @Test
  public void patchCrBrowserSourceAddsCatchAndIsIdempotent() {
    String patched = PlaywrightDriverCompat.patchCrBrowserSource(SAMPLE_CR_BROWSER);
    assertTrue(patched.contains("Browser context management is not supported"));
    assertTrue(patched.contains(".catch((e) =>"));
    assertEquals(patched, PlaywrightDriverCompat.patchCrBrowserSource(patched));

    String crlf = SAMPLE_CR_BROWSER.replace("\n", "\r\n");
    String patchedCrlf = PlaywrightDriverCompat.patchCrBrowserSource(crlf);
    assertTrue(patchedCrlf.contains("Browser context management is not supported"));
  }

  @Test
  public void listTargetsOverHttpParsesPagesAndSkipsNonHttp() throws Exception {
    assertNull(PlaywrightDriverCompat.listTargetsOverHttp("ws://127.0.0.1:9222/devtools/browser", 1000));

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/json/list", exchange -> {
      byte[] body = """
          [
            {"id":"PAGE1","type":"page","title":"MiWang","url":"http://tauri.localhost/mobile/login"},
            {"id":"SW1","type":"service_worker","title":"SW","url":"http://tauri.localhost/sw.js"}
          ]
          """.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    });
    server.start();
    try {
      String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
      List<Kv> targets = PlaywrightDriverCompat.listTargetsOverHttp(endpoint, 2000);
      assertNotNull(targets);
      assertEquals(1, targets.size());
      assertEquals("PAGE1", targets.get(0).getStr("targetId"));
      assertEquals("MiWang", targets.get(0).getStr("title"));
      assertEquals("http://tauri.localhost/mobile/login", targets.get(0).getStr("url"));
    } finally {
      server.stop(0);
    }
  }
}
