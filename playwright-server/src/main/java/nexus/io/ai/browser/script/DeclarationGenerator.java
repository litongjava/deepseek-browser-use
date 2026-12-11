package nexus.io.ai.browser.script;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Build entry point: emit the same declaration as browserUse.help(). */
public final class DeclarationGenerator {
  private DeclarationGenerator() {}
  public static void main(String[] args) throws IOException {
    if (args.length != 1) { throw new IllegalArgumentException("Expected a declaration output directory"); }
    Path directory = Path.of(args[0]);
    Files.createDirectories(directory);
    Files.writeString(directory.resolve("browser-use.d.ts"), ScriptSchema.DECLARATIONS, StandardCharsets.UTF_8);
    Files.writeString(directory.resolve("playwright-members.md"),ScriptSchema.MEMBERS,StandardCharsets.UTF_8);
  }
}
