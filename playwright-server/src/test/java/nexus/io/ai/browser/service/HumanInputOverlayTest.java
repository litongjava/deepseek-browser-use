package nexus.io.ai.browser.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.jfinal.kit.Kv;

public class HumanInputOverlayTest {

  @Test
  public void recordOverlayAnswerUpdatesSingleAndMultiStepRequests() {
    BrowserInstance inst = new BrowserInstance(1001L, null, null, Path.of("."), null);
    Kv single = Kv.by("requestId", "hr-1").set("prompt", "Enter code").set("status", "pending").set("answer", null);
    inst.humanRequests.put("hr-1", single);

    assertTrue(HumanInputOverlay.recordOverlayAnswer(inst, "hr-1", "884210", "submit"));
    assertEquals("answered", single.getStr("status"));
    assertEquals("884210", single.getStr("answer"));
    assertEquals("page-overlay:submit", single.getStr("answerSource"));

    Kv s1 = Kv.by("stepId", "s1").set("prompt", "Scan QR").set("status", "pending");
    Kv s2 = Kv.by("stepId", "s2").set("prompt", "Confirm").set("status", "pending");
    Kv multi = Kv.by("requestId", "hr-2").set("status", "pending").set("steps", List.of(s1, s2));
    inst.humanRequests.put("hr-2", multi);

    assertTrue(HumanInputOverlay.recordOverlayAnswer(inst, "hr-2", "", "done"));
    assertEquals("answered", multi.getStr("status"));
    assertEquals("completed_on_page", multi.getStr("answer"));
    assertEquals("answered", s1.getStr("status"));
    assertEquals("answered", s2.getStr("status"));

    assertFalse(HumanInputOverlay.recordOverlayAnswer(inst, "missing", "x", "submit"));
  }

  @Test
  public void buildShowConfigExtractsStepPrompts() {
    Kv s1 = Kv.by("stepId", "s1").set("prompt", "Step A");
    Kv s2 = Kv.by("stepId", "s2").set("prompt", "Step B");
    Map<String, Object> cfg = HumanInputOverlay.buildShowConfig("hr-9", "Please login", 123456L, List.of(s1, s2));
    assertEquals(HumanInputOverlay.OVERLAY_HOST_ID, cfg.get("hostId"));
    assertEquals(HumanInputOverlay.BINDING_NAME, cfg.get("bindingName"));
    assertEquals("hr-9", cfg.get("requestId"));
    assertEquals("Please login", cfg.get("prompt"));
    assertEquals(123456.0, cfg.get("expiresAt"));
    assertEquals(List.of("Step A", "Step B"), cfg.get("steps"));
  }
}
