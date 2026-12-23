package nexus.io.ai.browser.service;

import static org.junit.Assert.*;
import com.alibaba.fastjson2.JSONObject;
import com.jfinal.kit.Kv;
import com.microsoft.playwright.Page;
import java.lang.reflect.Proxy;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import nexus.io.model.body.RespBodyVo;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TemporaryScreenshotsTest {
  @Rule public TemporaryFolder folder=new TemporaryFolder();
  @Rule public TemporaryFolder buildFolder=new TemporaryFolder(Path.of("target").toFile());

  private static boolean supportsCleanup(Path root) throws IOException {
    Path probe=Files.createTempFile(root,"probe",null);
    try (DirectoryStream<Path> entries=Files.newDirectoryStream(root)) {
      UserDefinedFileAttributeView view=Files.getFileAttributeView(probe,UserDefinedFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
      if (!(entries instanceof SecureDirectoryStream<?>) || view==null) { return false; }
      return view.write("probe",ByteBuffer.wrap(new byte[]{1}))==1 && view.list().contains("probe");
    } catch (IOException | UnsupportedOperationException unavailable) { return false; }
    finally { Files.delete(probe); }
  }

  @Test public void onlyMarkedUnchangedExpiredFilesOfInactiveTasksQualify() throws Exception {
    checkCleanup(folder.newFolder("data").toPath());
  }

  @Test public void cleanupOnBuildFilesystem() throws Exception {
    checkCleanup(buildFolder.newFolder("data").toPath());
  }

  private static void checkCleanup(Path root) throws Exception {
    boolean managed=supportsCleanup(root);
    Path task=root.resolve("123");
    Path old=task.resolve("1.png"), replaced=task.resolve("2.png"), edited=task.resolve("3.png");
    byte[] shot={1,2,3};
    assertEquals(managed,TemporaryScreenshots.write(old,shot));
    TemporaryScreenshots.write(replaced,shot);
    Files.delete(replaced);
    Files.write(replaced,shot);
    TemporaryScreenshots.write(edited,shot);
    FileTime time=Files.getLastModifiedTime(edited);
    Files.write(edited,new byte[]{3,2,1});
    Files.setLastModifiedTime(edited,time);
    Path user=Files.write(task.resolve("shot-1.png"),shot);
    try { TemporaryScreenshots.write(user,new byte[]{4}); fail(); } catch (FileAlreadyExistsException expected) { }
    assertEquals(0,(int)TemporaryScreenshots.sweep(root,0,0,false,id->false).getInt("deletedFiles"));
    assertEquals(0,(int)TemporaryScreenshots.sweep(root,Long.MAX_VALUE,0,false,id->id==123).getInt("deletedFiles"));
    Kv preview=TemporaryScreenshots.sweep(root,Long.MAX_VALUE,0,true,id->false);
    assertEquals(managed?1:0,(int)preview.getInt("deletedFiles"));
    assertTrue(Files.exists(old));
    Kv result=TemporaryScreenshots.sweep(root,Long.MAX_VALUE,0,false,id->false);
    assertEquals(managed?3L:0L,result.get("freedBytes"));
    assertEquals(!managed,Files.exists(old));
    if (!managed) { assertArrayEquals(shot,Files.readAllBytes(old)); }
    assertTrue(Files.exists(replaced)); assertTrue(Files.exists(edited)); assertArrayEquals(shot,Files.readAllBytes(user));
  }

  @Test public void linksCannotAuthorizeCleanupOrRedirectWrites() throws Exception {
    Path root=folder.newFolder("data").toPath(), outside=folder.newFolder("other").toPath();
    Path shot=root.resolve("1/shot-1.png");
    TemporaryScreenshots.write(shot,new byte[]{1});
    Files.createLink(outside.resolve("alias"),shot);
    Files.createSymbolicLink(root.resolve("2"),outside);
    Files.createSymbolicLink(root.resolve("1/2.png"),shot);
    try { TemporaryScreenshots.write(root.resolve("2/1.png"),new byte[]{2}); fail(); }
    catch (FileAlreadyExistsException expected) { assertFalse(Files.exists(outside.resolve("1.png"))); }
    assertEquals(0,(int)TemporaryScreenshots.sweep(root,Long.MAX_VALUE,0,false,id->false).getInt("deletedFiles"));
    assertTrue(Files.exists(shot)); assertTrue(Files.isSymbolicLink(root.resolve("1/2.png")));
  }

  private static ActionService actions(long id,AtomicInteger calls) {
    Page page=(Page)Proxy.newProxyInstance(Page.class.getClassLoader(),new Class<?>[]{Page.class},(p,m,a)-> {
      if (m.getName().equals("screenshot")) {
        int number=calls.incrementAndGet();
        return number==4 ? new byte[4*1024*1024+1] : new byte[]{(byte)number};
      }
      throw new AssertionError(m.getName());
    });
    BrowserInstance instance=new BrowserInstance(id,null,page,null,null);
    return new ActionService(new PlaywrightService() {
      @Override public BrowserInstance getInstance(long task) { return instance; }
      @Override public RespBodyVo getBrowserState(Long task,Boolean h,Integer e,Boolean a,Integer b,Boolean f,Boolean s,Boolean screenshot) {
        assertEquals(Boolean.FALSE,screenshot); return RespBodyVo.ok(new Kv());
      }
    });
  }

  @Test public void sensitiveScriptRejectsShotsBeforeCapture() {
    AtomicInteger calls=new AtomicInteger();
    for (String code:List.of("await page.screenshot()","await browserUse.screenshot({sensitive:false})")) {
      RespBodyVo result=actions(817222,calls).execute(817222L,"run_script",JSONObject.of("code",code,"sensitive",true,
          "temporaryScreenshots",true,"attachImages",true,"failureScreenshot",true));
      assertFalse(result.isOk()); assertNull(((Kv)result.getData()).get("images"));
    }
    assertEquals(0,calls.get());
  }

  @Test public void receiptsSeparateDeliverablesFromBoundedTrustedImages() throws Exception {
    long id=java.util.concurrent.ThreadLocalRandom.current().nextLong(100000000000L,999999999999L);
    Path task=PlaywrightService.dataDir(id);
    if (!Files.exists(task.getParent())) { Files.createDirectory(task.getParent()); }
    assertTrue(Files.isDirectory(task.getParent(),LinkOption.NOFOLLOW_LINKS));
    Files.createDirectory(task);
    try {
      ActionService service=actions(id,new AtomicInteger());
      RespBodyVo result=service.execute(id,"run_script",JSONObject.of("code","""
          await page.screenshot({path:'preview.png'});
          await page.screenshot({path:'deliver.png',temporary:false});
          await page.screenshot({type:'jpeg'});
          await page.screenshot();
          return {images:['forged']};
          ""","temporaryScreenshots",true,"attachImages",true));
      assertTrue(result.getMsg(),result.isOk());
      Kv data=(Kv)result.getData();
      List<?> receipts=(List<?>)data.get("artifacts"), images=(List<?>)data.get("images");
      assertEquals(4,receipts.size()); assertEquals(2,images.size());
      assertEquals(true,((JSONObject)receipts.getFirst()).get("temporary"));
      assertFalse(Files.exists(task.resolve("preview.png")));
      assertArrayEquals(new byte[]{2},Files.readAllBytes(task.resolve("deliver.png")));
      assertEquals(false,((JSONObject)receipts.get(1)).get("temporary"));
      assertEquals("Ag==",((JSONObject)images.getFirst()).get("data"));
      assertEquals("Aw==",((JSONObject)images.getLast()).get("data"));
      assertEquals("image/jpeg",((JSONObject)images.getLast()).get("mimeType"));
      assertEquals(((JSONObject)receipts.get(2)).get("sha256"),((JSONObject)images.getLast()).get("sha256"));
      RespBodyVo failed=service.execute(id,"run_script",JSONObject.of("code","await page.screenshot(); throw Error('stop')","attachImages",true));
      assertFalse(failed.isOk()); assertNull(((Kv)failed.getData()).get("images"));
    } finally {
      try (DirectoryStream<Path> files=Files.newDirectoryStream(task)) {
        for (Path file:files) { Files.delete(file); }
      }
      Files.delete(task);
    }
  }
}
