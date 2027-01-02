package me.itzg.helpers.assertcmd;

import static com.github.stefanbirkner.systemlambda.SystemLambda.tapSystemErrNormalized;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class FileContainsTest {

  @Test
  void successOnMatch(@TempDir Path tempDir) throws IOException {
    final Path textFile = Files.write(tempDir.resolve("testing.txt"),
        Arrays.asList("first line", "second line")
    );

    final int exitCode = new CommandLine(new FileContains())
        .execute(
            "--file=" + textFile,
            "--expect=second"
        );

    assertThat(exitCode).isEqualTo(0);
  }

  @Test
  void failOnMissingFile(@TempDir Path tempDir) throws Exception {
    final Path absentFile = tempDir.resolve("absent.txt");

    final String errOut = tapSystemErrNormalized(() -> {
      final int exitCode = new CommandLine(new FileContains())
          .execute(
              "--file=" + absentFile,
              "--expect=any"
          );

      assertThat(exitCode).isEqualTo(1);
    });

    assertThat(errOut).isEqualTo("The file " + absentFile
        + " does not exist\n");
  }

  @Test
  void failOnMissingText(@TempDir Path tempDir) throws Exception {
    final Path textFile = Files.write(tempDir.resolve("testing.txt"),
        Arrays.asList("first line", "second line")
    );

    final String errOut = tapSystemErrNormalized(() -> {
      final int exitCode = new CommandLine(new FileContains())
          .execute(
              "--file=" + textFile,
              "--expect=missing"
          );

      assertThat(exitCode).isEqualTo(1);
    });

    assertThat(errOut).isEqualTo("The text 'missing' was not found in the file "
        + textFile + "\n");
  }

  @Test
  void failOnCaseMismatch(@TempDir Path tempDir) throws IOException {
    final Path textFile = Files.writeString(tempDir.resolve("testing.txt"), "Hello World");

    final int exitCode = new CommandLine(new FileContains())
        .execute(
            "--file=" + textFile,
            "--expect=hello"
        );

    assertThat(exitCode).isEqualTo(1);
  }

  @Test
  void successOnIgnoreCase(@TempDir Path tempDir) throws IOException {
    final Path textFile = Files.writeString(tempDir.resolve("testing.txt"), "Hello World");

    final int exitCode = new CommandLine(new FileContains())
        .execute(
            "--file=" + textFile,
            "--expect=hello",
            "--ignore-case"
        );

    assertThat(exitCode).isEqualTo(0);
  }

  @Test
  void successOnShortIgnoreCaseOption(@TempDir Path tempDir) throws IOException {
    final Path textFile = Files.writeString(tempDir.resolve("testing.txt"), "Hello World");

    final int exitCode = new CommandLine(new FileContains())
        .execute(
            "--file=" + textFile,
            "--expect=HELLO",
            "-i"
        );

    assertThat(exitCode).isEqualTo(0);
  }
}
