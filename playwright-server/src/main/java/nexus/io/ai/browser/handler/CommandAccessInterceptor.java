package nexus.io.ai.browser.handler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import nexus.io.model.body.RespBodyVo;
import nexus.io.tio.boot.http.interceptor.HttpInteceptorConfigure;
import nexus.io.tio.boot.http.interceptor.HttpInterceptorModel;
import nexus.io.tio.boot.server.TioBootServer;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.common.RequestLine;
import nexus.io.tio.http.server.intf.HttpRequestInterceptor;
import nexus.io.tio.utils.environment.EnvUtils;

/** Protect the entire dispatch path: a batch or recipe may itself invoke a registry command. */
public final class CommandAccessInterceptor implements HttpRequestInterceptor {
  private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

  public static void install(TioBootServer server) {
    HttpInteceptorConfigure config = server.getHttpInteceptorConfigure();
    if (config == null) { config = new HttpInteceptorConfigure(); }
    HttpInterceptorModel model = new HttpInterceptorModel();
    model.setName("browser-command-access");
    model.addBlockUrl("/playwright/command");
    model.setInterceptor(new CommandAccessInterceptor());
    config.add(model);
    server.setHttpInteceptorConfigure(config);
  }

  static boolean allowed(String bind, String host, String origin, String token, String authorization) {
    if (token != null && !token.isBlank()) {
      return authorization != null && MessageDigest.isEqual(("Bearer " + token).getBytes(StandardCharsets.UTF_8),
          authorization.getBytes(StandardCharsets.UTF_8));
    }
    // Host is an additional DNS-rebinding check, never evidence of a loopback listener.
    return bind != null && LOOPBACK.contains(bind) && origin == null && host != null
        && host.matches("(?i)(localhost|127\\.0\\.0\\.1|\\[::1\\])(:[0-9]+)?");
  }

  @Override public HttpResponse doBeforeHandler(HttpRequest req, RequestLine line, HttpResponse response) {
    if (allowed(req.getHttpConfig().getBindIp(), req.getHeader("host"), req.getHeader("origin"),
        EnvUtils.get("DSB_SERVER_TOKEN"), req.getHeader("authorization"))) { return null; }
    response.setStatus(403);
    response.body(RespBodyVo.fail(403, "A configured DSB_SERVER_TOKEN and matching bearer token are required"));
    return response;
  }

  @Override public void doAfterHandler(HttpRequest req, RequestLine line, HttpResponse response, long cost) {}
}
