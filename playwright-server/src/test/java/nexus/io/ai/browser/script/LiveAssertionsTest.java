package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import java.util.List;
import org.junit.*;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/** Both outcomes go through dsb and Playwright, not a stub that accepts arbitrary matcher names. */
@RunWith(Parameterized.class)
public class LiveAssertionsTest {
  @Parameterized.Parameters(name="{0}") public static List<Object[]> matchers() {
    return List.of(new Object[][] {
        {"toBeEnabled", "save", "disabled", ""},
        {"toBeDisabled", "disabled", "save", ""},
        {"toBeEditable", "field", "readonly", ""},
        {"toBeChecked", "checked", "unchecked", ""},
        {"toBeFocused", "field", "save", ""},
        {"toBeEmpty", "field", "readonly", ""},
        {"toBeAttached", "save", "absent", ""},
        {"toBeInViewport", "save", "outside", ""},
        {"toHaveAttribute", "save", "disabled", "'title', /^Save$/i, "},
        {"toHaveClass", "save", "disabled", "'primary', "},
        {"toHaveCSS", "save", "disabled", "'opacity', '0.5', "}
    });
  }
  @Parameterized.Parameter public String name;
  @Parameterized.Parameter(1) public String matching;
  @Parameterized.Parameter(2) public String mismatching;
  @Parameterized.Parameter(3) public String arguments;

  private LiveBridgeTest.Output check(String id) throws Exception {
    String task=System.getProperty("dsb.live.id");
    Assume.assumeNotNull(task);
    String source="""
        await page.setContent(`<button id=save class=primary title=Save style="opacity:0.5">保存</button>
          <button disabled id=disabled title=Cancel style="opacity:1">取消</button>
          <input id=field><input readonly id=readonly value=content>
          <input type=checkbox checked id=checked><input type=checkbox id=unchecked>
          <div id=outside style="position:fixed;top:200vh">outside</div>`);
        await page.locator('#field').focus();
        const target='%s'==='save' ? page.getByRole('button',{name:'保存'}) : page.locator('#%s');
        await expect(target).%s(%s{timeout:400});
        return {passed:true};
        """.formatted(id,id,name,arguments);
    return LiveBridgeTest.probeOnTask(task,source);
  }
  @Test public void matches() throws Exception {
    LiveBridgeTest.Output out=check(matching);
    assertEquals(out.text(),0,out.exit());
    assertTrue(out.text(),out.text().contains("\"passed\":true"));
  }
  @Test public void rejectsMismatch() throws Exception {
    LiveBridgeTest.Output out=check(mismatching);
    assertEquals(out.text(),2,out.exit());
    assertTrue(out.text(),out.text().contains("expect."+name+" failed"));
    if (name.equals("toBeEnabled")) { assertTrue(out.text(),out.text().contains("expected: enabled; actual: disabled")); }
  }
}
