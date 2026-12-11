package nexus.io.ai.browser.script;

import com.alibaba.fastjson2.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import nexus.io.ai.browser.service.PlaywrightService;

final class ScriptArtifact {
  static String capture(PlaywrightCall scope,long task,Object target,Class<?> api,String method,JSONArray args) {
    if (args.size()>1) { throw new IllegalArgumentException("Expected one options object"); }
    JSONObject opts=args.isEmpty()?new JSONObject():new JSONObject(args.getJSONObject(0));
    String suffix=method.equals("pdf")?"pdf": "jpeg".equals(opts.getString("type"))?"jpeg":"png";
    Object name=opts.remove("path");
    String file=name==null?UUID.randomUUID()+"."+suffix:name.toString();
    if (!file.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,120}\\."+suffix)) { throw new IllegalArgumentException("Expected a task-local ."+suffix+" filename"); }
    try {
      Path dest=Files.createDirectories(PlaywrightService.dataDir(task)).resolve(file);
      byte[] bytes=(byte[])PlaywrightArguments.invoke(scope,target,api,method,JSONArray.of(opts));
      Files.write(dest,bytes,StandardOpenOption.CREATE_NEW); return dest.toString();
    } catch (IOException e) { throw new IllegalArgumentException("Cannot create task artifact: "+file,e); }
  }
  private ScriptArtifact() {}
}
