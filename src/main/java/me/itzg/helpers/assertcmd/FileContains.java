package me.itzg.helpers.assertcmd;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.ExitCode;
import picocli.CommandLine.Option;

@Command(name = "fileContains")
class FileContains implements Callable<Integer> {
  @Option(names = "--file", description = "File to search", required = true)
  Path file;

  @Option(names = "--expect", description = "Text to find", required = true)
  String expectedText;

  @Option(names = {"-i", "--ignore-case"}, description = "Ignore case when searching")
  boolean ignoreCase;

  @Override
  public Integer call() throws Exception {
    if (!Files.exists(file)) {
      System.err.printf("The file %s does not exist%n", file);
      return ExitCode.SOFTWARE;
    }

    String content = Files.readString(file);
    String search = expectedText;
    if (ignoreCase) {
      content = content.toLowerCase(Locale.ROOT);
      search = search.toLowerCase(Locale.ROOT);
    }

    if (!content.contains(search)) {
      System.err.printf("The text '%s' was not found in the file %s%n",
          expectedText, file);
      return ExitCode.SOFTWARE;
    }

    return ExitCode.OK;
  }
}
