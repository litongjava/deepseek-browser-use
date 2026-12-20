package nexus.io.ai.browser.service;

import com.alibaba.fastjson2.JSONObject;
import nexus.io.model.body.RespBodyVo;
import nexus.io.jfinal.aop.Aop;
import org.junit.Test;
import static org.junit.Assert.*;

public class ServerScriptDispatchTest {
  private static JSONObject run(long id, String code, JSONObject options) {
    options.put("code", code);
    ActionService actions = Aop.get(ActionService.class);
    RespBodyVo response = actions.execute(id,"run_script",options);
    return JSONObject.parseObject(com.alibaba.fastjson2.JSON.toJSONString(response));
  }

  @Test public void aFailureMessageCarriesItsCodeOnce() {
    assertEquals("[TASK_NOT_FOUND] no task", ScriptSession.coded("TASK_NOT_FOUND", "no task"));
    assertEquals("[TASK_NOT_FOUND] no task", ScriptSession.coded("TASK_NOT_FOUND", "[TASK_NOT_FOUND] no task"));
    assertEquals("no task", ScriptSession.coded(null, "no task"));
  }

  @Test public void namedCallsReuseControllerAndFailWithStep() {
    JSONObject r = run(817223L,"await browserUse.listMethods(); await browserUse.goToUrl({})",new JSONObject());
    assertFalse(r.toString(), r.getBooleanValue("ok"));
    JSONObject d = r.getJSONObject("data");
    assertEquals(r.toString(),2,d.getIntValue("stepCount"));
    assertTrue(r.toString(),d.getJSONArray("steps").getJSONObject(0).getBooleanValue("ok"));
    assertEquals(2,d.getJSONObject("failedStep").getIntValue("step"));
  }

  @Test public void throwingStepDoesNotRecordSensitiveInput() {
    JSONObject r = run(817224L,"await browserUse.inputText({text:'sensitive-test-marker',sensitive:true})",new JSONObject());
    assertFalse(r.toString(),r.getBooleanValue("ok"));
    JSONObject d = r.getJSONObject("data");
    assertEquals(1,d.getIntValue("stepCount"));
    assertFalse(d.toString(),d.toString().contains("sensitive-test-marker"));
  }

  @Test public void caughtErrorsCannotResetStepBudget() {
    JSONObject r = run(817225L,"for(let i=0;i<201;i++) { try { browserUse.log(i) } catch(e) {} } return true",new JSONObject());
    assertFalse(r.toString(),r.getBooleanValue("ok"));
    assertEquals("STEP_LIMIT",r.getJSONObject("data").getString("errorCode"));
    assertEquals(200,r.getJSONObject("data").getIntValue("stepCount"));
  }

  @Test public void totalTimeoutInterruptsGuest() {
    JSONObject r = run(817226L,"while (true) {}",JSONObject.of("timeoutMs",120));
    assertFalse(r.toString(),r.getBooleanValue("ok"));
    assertTrue(r.toString(),r.toString().toLowerCase(java.util.Locale.ROOT).contains("timeout"));
  }
}
