package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.*;
import java.io.IOException;
import java.io.File;
import java.nio.file.*;
import java.util.UUID;
import nexus.io.ai.browser.service.PlaywrightService;
import nexus.io.ai.browser.service.TemporaryScreenshots;
import nexus.io.ai.browser.upload.UploadStore;

final class ScriptArtifact {
  static JSONObject capture(PlaywrightCall scope,long task,Object target,Class<?> api,String method,JSONArray args,Runnable dispatch) {
    if (args.size()>1) { throw new IllegalArgumentException("Expected one options object"); }
    JSONObject opts=args.isEmpty()?new JSONObject():new JSONObject(args.getJSONObject(0));
    String suffix=method.equals("pdf")?"pdf": "jpeg".equals(opts.getString("type"))?"jpeg":"png";
    Object name=opts.remove("path");
    String file=name==null?UUID.randomUUID()+"."+suffix:name instanceof String s?s:"";
    Path root=PlaywrightService.dataDir(task).toAbsolutePath().normalize();
    Path dest=destination(root,file,suffix);
    boolean screenshot=method.equals("screenshot");
    boolean temporary=screenshot && (name==null || scope.temporaryScreenshots);
    if (screenshot && opts.containsKey("temporary")) {
      if (!(opts.remove("temporary") instanceof Boolean flag)) { throw new IllegalArgumentException("temporary must be boolean"); }
      temporary=flag;
    }
    if (temporary) { dest=root.resolve("dsb-"+UUID.randomUUID()+"."+suffix); }
    byte[] bytes=(byte[])PlaywrightArguments.invoke(scope,target,api,method,JSONArray.of(opts),dispatch);
    JSONObject receipt=write(root,dest,bytes);
    if (screenshot) {
      receipt.put("temporary",temporary);
      if (temporary) {
        receipt.put("managed",TemporaryScreenshots.mark(Path.of(receipt.getString("path")),bytes));
      }
      scope.image(bytes,suffix,receipt.getString("sha256"));
    }
    return receipt;
  }

  static Path destination(Path root,String file,String suffix) {
    String allowed="Use a relative ."+suffix+" path under the task directory (e.g. shots/view."+suffix+"); no absolute paths, .. or links";
    if (!file.endsWith("."+suffix)) { throw new IllegalArgumentException(allowed); }
    for (String part:file.split("/",-1)) {
      if (part.isBlank() || part.equals(".") || part.equals("..") || part.matches(".*[\\p{Cntrl}\\\\:*?\"<>|%#].*") || part.chars().anyMatch(Character::isISOControl)) {
        throw new IllegalArgumentException(allowed);
      }
    }
    Path dest=root.resolve(file);
    try {
      // Create each missing level only after checking its parent, including data/ and the task ID.
      Path dir=root.getParent();
      ensureDirectory(dir,allowed);
      for (Path part:dir.relativize(dest.getParent())) {
        dir=dir.resolve(part);
        ensureDirectory(dir,allowed);
      }
      if (Files.isSymbolicLink(dest)) { throw new IllegalArgumentException(allowed); }
      return dest;
    } catch (IOException e) { throw new IllegalArgumentException("Cannot create artifact directory: "+e.getMessage(),e); }
  }

  private static void ensureDirectory(Path dir,String allowed) throws IOException {
    if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) {
      try { Files.createDirectory(dir); }
      catch (FileAlreadyExistsException e) {
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) { throw new IllegalArgumentException(allowed); }
      }
    }
  }

  static JSONObject write(Path root,Path dest,byte[] bytes) {
    try {
      try { Files.write(dest,bytes,StandardOpenOption.CREATE_NEW); }
      catch (FileAlreadyExistsException collision) {
        // Task IDs and user-supplied names can be reused. Preserve the first run's evidence.
        String name=dest.getFileName().toString();
        dest=dest.resolveSibling(UUID.randomUUID()+name.substring(name.lastIndexOf('.')));
        Files.write(dest,bytes,StandardOpenOption.CREATE_NEW);
      }
      return JSONObject.of("path",dest.toString(),"relativePath",root.relativize(dest).toString().replace(File.separatorChar,'/'),
          "size",bytes.length,"sha256",UploadStore.sha256(bytes));
    } catch (IOException e) { throw new IllegalArgumentException("Cannot write task artifact: "+e.getMessage(),e); }
  }
  private ScriptArtifact() {}
}
