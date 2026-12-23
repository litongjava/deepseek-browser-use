package nexus.io.ai.browser.service;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import com.jfinal.kit.Kv;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.LongPredicate;
import java.util.regex.Pattern;
import nexus.io.ai.browser.upload.UploadStore;

/** The ownership record travels with the file, not with a reusable task ID or filename. */
public final class TemporaryScreenshots {
  private static final String MARK = "dsb.temporary.v1";
  private static final Pattern NAME = Pattern.compile("(dsb-[0-9a-f-]{36}\\.(png|jpeg)|(shot-)?[0-9]+\\.png)");
  private TemporaryScreenshots() {}

  private static String identity(Path file, BasicFileAttributes attrs) {
    return file.toAbsolutePath().normalize()+"|"+attrs.fileKey()+"|"+attrs.creationTime()+"|"+attrs.lastModifiedTime()+"|"+attrs.size()+"|";
  }

  private static BasicFileAttributes attributes(Path file) throws IOException {
    BasicFileAttributes attrs=Files.readAttributes(file,BasicFileAttributes.class,NOFOLLOW_LINKS);
    if (!attrs.isRegularFile() || attrs.fileKey()==null || !Integer.valueOf(1).equals(Files.getAttribute(file,"unix:nlink",NOFOLLOW_LINKS))) {
      throw new IOException("Not a unique regular file");
    }
    return attrs;
  }

  static boolean write(Path file,byte[] bytes) throws IOException {
    Path task=file.getParent();
    for (Path dir:List.of(task.getParent(),task)) {
      if (!Files.isDirectory(dir,NOFOLLOW_LINKS)) {
        try { Files.createDirectory(dir); }
        catch (FileAlreadyExistsException collision) {
          if (!Files.isDirectory(dir,NOFOLLOW_LINKS)) { throw collision; }
        }
      }
    }
    Files.write(file,bytes,StandardOpenOption.CREATE_NEW);
    return mark(file,bytes);
  }

  public static boolean mark(Path file,byte[] bytes) {
    try {
      BasicFileAttributes attrs=attributes(file);
      UserDefinedFileAttributeView view=Files.getFileAttributeView(file,UserDefinedFileAttributeView.class,NOFOLLOW_LINKS);
      if (view==null || attrs.size()!=bytes.length || !NAME.matcher(file.getFileName().toString()).matches()) { return false; }
      try (DirectoryStream<Path> entries=Files.newDirectoryStream(file.getParent())) {
        if (!(entries instanceof SecureDirectoryStream<?>)) { return false; }
      }
      byte[] value=(identity(file,attrs)+UploadStore.sha256(bytes)).getBytes(StandardCharsets.UTF_8);
      return value.length<=4096 && view.write(MARK,ByteBuffer.wrap(value))==value.length
          && matches(file,attributes(file));
    } catch (IOException | RuntimeException unsupported) { return false; }
  }

  private static boolean matches(Path file,BasicFileAttributes attrs) throws IOException {
    UserDefinedFileAttributeView view=Files.getFileAttributeView(file,UserDefinedFileAttributeView.class,NOFOLLOW_LINKS);
    if (view==null || !view.list().contains(MARK)) { return false; }
    ByteBuffer buffer=ByteBuffer.allocate(4096);
    view.read(MARK,buffer);
    String record=StandardCharsets.UTF_8.decode(buffer.flip()).toString();
    String prefix=identity(file,attrs);
    if (!record.startsWith(prefix)) { return false; }
    MessageDigest digest;
    try { digest=MessageDigest.getInstance("SHA-256"); }
    catch (java.security.NoSuchAlgorithmException unavailable) { return false; }
    try (java.io.InputStream input=Files.newInputStream(file,NOFOLLOW_LINKS)) {
      byte[] chunk=new byte[65536];
      int size;
      while ((size=input.read(chunk))!=-1) { digest.update(chunk,0,size); }
    }
    return record.equals(prefix+HexFormat.of().formatHex(digest.digest()));
  }

  static Kv sweep(Path root,long cutoff,int keep,boolean preview,LongPredicate active) {
    List<Kv> files=new ArrayList<>();
    Kv report=Kv.by("files",files).set("deletedFiles",0).set("freedBytes",0L);
    if (!Files.isDirectory(root,NOFOLLOW_LINKS)) { return report; }
    int count=0;
    long bytes=0;
    try (DirectoryStream<Path> tasks=Files.newDirectoryStream(root)) {
      for (Path dir:tasks) {
        String id=dir.getFileName().toString();
        if (!id.matches("[0-9]{1,19}") || !Files.isDirectory(dir,NOFOLLOW_LINKS)) { continue; }
        long task;
        try { task=Long.parseLong(id); } catch (NumberFormatException invalid) { continue; }
        if (active.test(task)) { continue; }
        Map<Path,BasicFileAttributes> candidates=new HashMap<>();
        try (DirectoryStream<Path> entries=Files.newDirectoryStream(dir)) {
          for (Path file:entries) {
            if (!NAME.matcher(file.getFileName().toString()).matches()) { continue; }
            try {
              BasicFileAttributes attrs=attributes(file);
              if (attrs.lastModifiedTime().toMillis()<cutoff || keep>0) {
                if (matches(file,attrs)) { candidates.put(file,attrs); }
              }
            } catch (IOException | RuntimeException ignored) { /* Unknown ownership: preserve. */ }
          }
          List<Path> sorted=new ArrayList<>(candidates.keySet());
          sorted.sort(Comparator.comparing((Path file)->candidates.get(file).lastModifiedTime()).reversed());
          for (int i=keep;i<sorted.size();i++) {
            Path file=sorted.get(i);
            BasicFileAttributes attrs=candidates.get(file);
            if (attrs.lastModifiedTime().toMillis()>=cutoff) { continue; }
            try {
              if (!Files.isDirectory(root,NOFOLLOW_LINKS) || !Files.isDirectory(dir,NOFOLLOW_LINKS)
                  || !identity(file,attrs).equals(identity(file,attributes(file))) || active.test(task)) { continue; }
              if (!preview) {
                if (!(entries instanceof SecureDirectoryStream<Path> secure)) { continue; }
                secure.deleteFile(file.getFileName());
              }
              count++; bytes+=attrs.size();
              if (files.size()<100) { files.add(Kv.by("taskId",id).set("path",file.toString()).set("size",attrs.size())); }
            } catch (IOException ignored) { /* Preserve on concurrent changes. */ }
          }
        } catch (IOException | DirectoryIteratorException ignored) { /* Skip inaccessible task directories. */ }
      }
    } catch (IOException | DirectoryIteratorException ignored) { /* Return partial results. */ }
    return report.set("deletedFiles",count).set("freedBytes",bytes).set("truncated",count>files.size());
  }
}
