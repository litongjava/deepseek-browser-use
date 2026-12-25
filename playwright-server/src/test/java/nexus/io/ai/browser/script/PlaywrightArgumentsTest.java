package nexus.io.ai.browser.script;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.alibaba.fastjson2.JSONArray;
import com.microsoft.playwright.Locator;

public class PlaywrightArgumentsTest {
  /** The reply must name the way that works, not the type of whichever overload came last. */
  @Test
  public void aHostPathIsAnsweredWithTheUploadCommand() {
    for (Object files : new Object[] {"/home/user/card.png", JSONArray.of("/home/user/card.png")}) {
      try {
        PlaywrightArguments.invoke(null, null, Locator.class, "setInputFiles", JSONArray.of(files));
      } catch (IllegalArgumentException refused) {
        assertEquals(PlaywrightArguments.STAGED_ONLY, refused.getMessage());
        continue;
      }
      fail("a host path was accepted");
    }
  }
}
