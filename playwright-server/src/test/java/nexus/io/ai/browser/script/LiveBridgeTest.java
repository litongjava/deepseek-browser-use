package nexus.io.ai.browser.script;

import static org.junit.Assert.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.*;

/** Opt in with -Ddsb.live.id=<owned ephemeral task>; never allocate or borrow another user's task. */
public class LiveBridgeTest {
  private HttpServer fixture;
  private String url, id;
  private record Output(int exit,String text,long ms) {}
  @Before public void localPage() throws Exception {
    id=System.getProperty("dsb.live.id"); Assume.assumeNotNull(id);
    fixture=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    fixture.createContext("/",ex -> {
      byte[] html="<title>Counter</title><button onclick='n.textContent++'>Increment</button><output id=n>0</output>".getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().set("Content-Type","text/html"); ex.sendResponseHeaders(200,html.length);
      try (OutputStream out=ex.getResponseBody()) { out.write(html); }
    });
    fixture.start(); url="http://127.0.0.1:"+fixture.getAddress().getPort()+"/";
  }
  @After public void stop() { if (fixture!=null) { fixture.stop(0); } }
  private Output probe(String source,String... flags) throws Exception {
    List<String> command=new ArrayList<>(List.of("dsb","--no-record","-e",source,"--arg","url="+url,"--timeout","15"));
    command.addAll(List.of(flags));
    ProcessBuilder pb=new ProcessBuilder(command).redirectErrorStream(true);
    pb.environment().put("DSB_TASK_ID",id);
    long start=System.nanoTime(); Process p=pb.start(); String text=new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
    Output result=new Output(p.waitFor(),text.strip(),(System.nanoTime()-start)/1_000_000);
    System.out.println("dsb wall="+result.ms+"ms exit="+result.exit+" "+result.text); return result;
  }
  @Test public void memberTableOnLocalPage() throws Exception {
    String table;
    try (InputStream in=getClass().getResourceAsStream("/server-script/coverage.js")) { table=new String(in.readAllBytes(),StandardCharsets.UTF_8); }
    Output out=probe(table); assertEquals(out.text,0,out.exit); assertTrue(out.text,out.text.contains("once:A"));
  }
  @Test public void secureClipboardAndRoutedResponse() throws Exception {
    Output out=probe("""
        const u=browserUse.args.url; await page.goto(u); await context.grantPermissions(['clipboard-read','clipboard-write'],{origin:u});
        const clipboard=await page.evaluate(async()=>{const c=navigator.clipboard, old=await c.readText();
          try { await c.writeText('b4-round-trip'); return await c.readText(); } finally { await c.writeText(old); }});
        const path=u+'r'; await page.route(path,async r=>await r.fulfill({status:201,json:{v:17}}));
        const seen=[], req=m=>seen.push(m.method()), res=m=>seen.push(m.status());
        page.on('request',req); page.on('response',res); const wait=page.waitForResponse(r=>r.status()===201);
        await page.goto(path); const response=await wait; await page.unroute(path); page.off('request',req); page.off('response',res);
        if (!seen.includes('GET') || !seen.includes(201) || response.json().v!==17 || clipboard!=='b4-round-trip') throw Error('network/clipboard mismatch');
        page.once('dialog',d=>d.accept('accepted')); const dialog=await page.evaluate(()=>prompt('test'));
        if(dialog!=='accepted') throw Error('dialog mismatch');
        let download; page.once('download',d=>{download=d.suggestedFilename()});
        await page.setContent('<a href="data:text/plain,B4" download="b4-event.txt">Download</a>'); await page.click('a');
        if(!download) await page.waitForTimeout(150);
        if(download!=='b4-event.txt') throw Error('download mismatch'); return {clipboard,status:response.status(),dialog,download};
        """); assertEquals(out.text,0,out.exit);
  }
  @Test public void compactFailureAndCounterTiming() throws Exception {
    Output out=probe("await page.goto(browserUse.args.url+'?token='+browserUse.args.secret); await page.setContent('<input id=n><input id=p type=password>'); await page.fill('#n','visible'); await page.fill('#p',browserUse.args.secret); await page.click('#absent',{timeout:60})","--arg","secret=b4-private-marker");
    assertEquals(out.text,2,out.exit); assertTrue(out.text,out.text.startsWith("error SCRIPT_CALL_FAILED at step 5 page.click:"));
    assertTrue(out.text,out.text.contains("value=visible")); assertTrue(out.text,out.text.contains("value=[redacted]"));
    assertFalse(out.text,out.text.contains("b4-private-marker") || out.text.contains("execution"));
    assertTrue(out.text,out.text.contains("?token=[redacted]")); assertFalse(out.text,out.text.contains("function.mjs:"));
    for (int i=0;i<3;i++) {
      Output counter=probe("await page.goto(browserUse.args.url); await page.click('button'); return Number(await page.textContent('output'))","--verbose");
      assertEquals(counter.text,0,counter.exit); assertTrue(counter.text,counter.text.lines().anyMatch("1"::equals));
    }
    Output typo=probe("browserUse.getBrowserStte()","--verbose"); assertEquals(2,typo.exit); assertTrue(typo.text,typo.text.contains("did you mean getBrowserState"));
  }
}
