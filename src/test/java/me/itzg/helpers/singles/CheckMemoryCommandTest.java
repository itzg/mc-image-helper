package me.itzg.helpers.singles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import me.itzg.helpers.TestLoggingAppender;
import me.itzg.helpers.errors.ExitCodeMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import picocli.CommandLine.ExitCode;

class CheckMemoryCommandTest {

    private static final long GIGABYTE = 1024L * 1024 * 1024;

    @TempDir
    Path tempDir;

    private final OperatingSystemMXBean system = mock(OperatingSystemMXBean.class);

    private CheckMemoryCommand command;

    @BeforeEach
    void setUp() throws IOException {
        command = new CheckMemoryCommand();
        // 16G total with 8G available
        when(system.getTotalMemorySize()).thenReturn(16 * GIGABYTE);
        command.system = system;
        command.memInfo = Files.writeString(tempDir.resolve("meminfo"), """
            MemTotal:       16777216 kB
            MemFree:         1048576 kB
            MemAvailable:    8388608 kB
            """);
    }

    private List<String> executeAndGetWarnings(int expectedExitCode, String... args) {
        return TestLoggingAppender.captureLogs(CheckMemoryCommand.class, () ->
                assertThat(execute(args)).isEqualTo(expectedExitCode)
            ).stream()
            .filter(event -> event.getLevel() == Level.WARN)
            .map(ILoggingEvent::getFormattedMessage)
            .toList();
    }

    private int execute(String... args) {
        return new CommandLine(command)
            .setExitCodeExceptionMapper(new ExitCodeMapper())
            .execute(args);
    }

    @ParameterizedTest
    @ValueSource(strings = {"8g", "8388608K", "8589934592", "50%", ""})
    void fitsWithoutWarning(String value) {
        final List<String> warnings = executeAndGetWarnings(ExitCode.OK, "--init-memory", value, "--max-memory", value);

        assertThat(warnings).isEmpty();
    }

    @Test
    void failsWhenInitialExceedsAvailable() {
        final List<String> warnings = executeAndGetWarnings(ExitCode.SOFTWARE, "--init-memory", "8193M");

        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("Initial memory of 8193M exceeds the available memory of 8192 MB");
    }

    @Test
    void failsWhenMaximumExceedsTotal() {
        final List<String> warnings = executeAndGetWarnings(ExitCode.SOFTWARE, "--max-memory", "1T");

        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("Maximum memory of 1T exceeds the total memory of 16384 MB");
    }

    @Test
    void onlyWarnsWhenMaximumExceedsAvailable() {
        final List<String> warnings = executeAndGetWarnings(ExitCode.OK, "--max-memory", "15872M");

        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("exceeds the currently available memory of 8192 MB");
    }

    @Test
    void onlyWarnsWhenMaximumLeavesLittleOutsideOfHeap() {
        final List<String> warnings = executeAndGetWarnings(ExitCode.OK, "--max-memory", "15873M");

        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("of the total 16384 MB for the memory needed outside of the heap");
    }

    @ParameterizedTest
    @ValueSource(strings = {"512MB", "99999999999G"})
    void rejectsInvalidValues(String value) {
        assertThat(execute("--max-memory=" + value)).isEqualTo(ExitCode.USAGE);
    }

    @Test
    void failsWhenInitialExceedsMaximum() {
        final List<String> warnings = executeAndGetWarnings(ExitCode.SOFTWARE, "--init-memory", "4G", "--max-memory", "2G");

        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("Initial memory of 4G exceeds the maximum memory of 2G");
    }

    @Test
    void usesContainerLimit() {
        when(system.getTotalMemorySize()).thenReturn(4 * GIGABYTE);

        List<String> warnings = executeAndGetWarnings(ExitCode.OK, "--init-memory", "1G", "--max-memory", "3G");
        assertThat(warnings).isEmpty();

        warnings = executeAndGetWarnings(ExitCode.OK, "--max-memory", "75%");
        assertThat(warnings).isEmpty();

        warnings = executeAndGetWarnings(ExitCode.OK, "--max-memory", "4G");
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("leaves only 0 MB of the total 4096 MB");

        assertThat(execute("--max-memory", "5G")).isEqualTo(ExitCode.SOFTWARE);
    }

    @Test
    void doesNotWarnAboutMaximumWhenNotSet() {
        when(system.getTotalMemorySize()).thenReturn(GIGABYTE / 4);

        final List<String> warnings = executeAndGetWarnings(ExitCode.OK, "--init-memory", "128M");

        assertThat(warnings).isEmpty();
    }

    @Test
    void usesMemoryTolerance() {
        List<String> warnings = executeAndGetWarnings(ExitCode.OK, "--max-memory", "15G", "--memory-tolerance", "1G");
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("exceeds the currently available memory");

        warnings = executeAndGetWarnings(ExitCode.OK, "--max-memory", "15G", "--memory-tolerance", "2G");
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("leaves only 1024 MB of the total 16384 MB");

        warnings = executeAndGetWarnings(ExitCode.OK, "--max-memory", "15873M", "--memory-tolerance", "");
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("leaves only 511 MB of the total 16384 MB");
    }

    @Test
    void usesFreeMemoryWhenNotOnLinux() {
        command.memInfo = tempDir.resolve("missing");
        when(system.getFreeMemorySize()).thenReturn(2 * GIGABYTE);

        assertThat(execute("--init-memory", "2G")).isEqualTo(ExitCode.OK);
        assertThat(execute("--init-memory", "3G")).isEqualTo(ExitCode.SOFTWARE);
    }
}
