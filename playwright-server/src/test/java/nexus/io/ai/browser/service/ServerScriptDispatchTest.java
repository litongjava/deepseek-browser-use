package nexus.io.ai.browser.service;

import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import nexus.io.model.body.RespBodyVo;
import nexus.io.jfinal.aop.Aop;
import org.junit.Test;
import static org.junit.Assert.*;

public class ServerScriptDispatchTest {
  private static void failure(String code, String status, String... expected) {
    List<String> calls = new ArrayList<>();
    Locator locator = (Locator) Proxy.newProxyInstance(Locator.class.getClassLoader(), new Class<?>[]{Locator.class},
        (proxy, method, args) -> {
          if (method.getName().equals("innerText")) {
            calls.add("innerText");
            throw new IllegalStateException("Missing body");
          }
          return null;
        });
    Page page = (Page) Proxy.newProxyInstance(Page.class.getClassLoader(), new Class<?>[]{Page.class},
        (proxy, method, args) -> {
          calls.add(method.getName());
          return switch (method.getName()) {
            case "locator" -> locator;
            case "title" -> "Test";
            case "click" -> null;
            case "evaluate" -> throw new IllegalArgumentException("Use a relative .png path under the task directory");
            default -> throw new AssertionError(method.getName());
          };
        });
    BrowserInstance instance = new BrowserInstance(817227L,null,page,null,null);
    ActionService actions = new ActionService(new PlaywrightService() {
      @Override public BrowserInstance getInstance(long id) { return instance; }
      @Override public RespBodyVo getBrowserState(Long id, Boolean highlight, Integer expansion, Boolean elements,
          Integer max, Boolean frames, Boolean strict, Boolean screenshot) {
        calls.add("state");
        return RespBodyVo.ok(Kv.by("title","Test"));
      }
    });
    RespBodyVo result = actions.execute(817227L,"run_script",JSONObject.of("code",code));
    Kv data = (Kv)result.getData();
    assertFalse(data.toString(),result.isOk());
    assertEquals(data.toString(),"SCRIPT_CALL_FAILED",data.getStr("errorCode"));
    assertEquals(data.toString(),List.of(expected),calls);
    Kv execution = (Kv)data.get("execution");
    assertEquals(data.toString(),status,execution.getStr("actionStatus"));
    assertEquals(status.equals("not-started"),execution.get("retrySafe"));
    assertEquals(!status.equals("not-started"),execution.get("dispatchStarted"));
    assertEquals(status.equals("unknown") ? null : Boolean.valueOf(status.equals("completed")),execution.get("actionExecuted"));
  }

  @Test public void refusedArtifactAndFailedObservationsDispatchNoAction() {
    failure("await page.screenshot({path:'/tmp/view.png'})","not-started","state");
    failure("await page.title(); await page.locator('body').innerText()","not-started","title","locator","innerText","state");
    failure("await page.click('#go',{timeout:123,unknownOption:true})","not-started","state");
  }

  @Test public void oversizedReplyReportsTheStepWithoutRepeatingOrQuotingIt() {
    List<String> calls = new ArrayList<>();
    Page page = (Page) Proxy.newProxyInstance(Page.class.getClassLoader(), new Class<?>[]{Page.class},
        (proxy, method, args) -> { calls.add(method.getName()); return "x".repeat(1<<20); });
    BrowserInstance instance = new BrowserInstance(817228L,null,page,null,null);
    ActionService actions = new ActionService(new PlaywrightService() {
      @Override public BrowserInstance getInstance(long id) { return instance; }
    });
    RespBodyVo result = actions.execute(817228L,"run_script",JSONObject.of("code",
        "\nreturn await page.evaluate('secret-content', {private:1});"));
    Kv data = (Kv)result.getData();
    assertFalse(result.isOk());
    assertEquals(List.of("evaluate"),calls);
    assertEquals("page.evaluate",((Kv)data.get("failedStep")).getStr("method"));
    assertEquals(2,((JSONObject)data.get("cause")).getIntValue("line"));
    assertFalse((result.getMsg()+data).contains("secret-content"));
  }

  @Test public void observationsAndRefusalsCannotClearEarlierActions() {
    String click = "await page.click('#go',{timeout:100}); ";
    failure(click+"await page.locator('body').innerText()","completed","click","locator","innerText","state");
    failure(click+"await page.screenshot({path:'/tmp/view.png'})","completed","click","state");
    failure("await page.evaluate(()=>{document.body.click();return document.body.innerText})","unknown","evaluate","state");
    failure("try { await page.evaluate(()=>document.body.innerText) } catch {} "+click+"await page.locator('body').innerText()",
        "unknown","evaluate","click","locator","innerText","state");
  }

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
