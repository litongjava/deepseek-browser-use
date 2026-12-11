package nexus.io.ai.browser.handler;

import static org.junit.Assert.*;
import org.junit.Test;

public class CommandAccessInterceptorTest {
  @Test public void loopbackHeadersCannotAuthorizeARemoteListener() {
    assertFalse(CommandAccessInterceptor.allowed("0.0.0.0","localhost:10049",null,null,null));
    assertFalse(CommandAccessInterceptor.allowed("127.0.0.1","localhost:10049","https://example.org",null,null));
    assertTrue(CommandAccessInterceptor.allowed("127.0.0.1","localhost:10049",null,null,null));
    assertFalse(CommandAccessInterceptor.allowed("0.0.0.0","host",null,"test-token",null));
    assertTrue(CommandAccessInterceptor.allowed("0.0.0.0","host",null,"test-token","Bearer test-token"));
  }
}
