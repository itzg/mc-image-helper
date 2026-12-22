package me.itzg.helpers.singles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import me.itzg.helpers.errors.ExitCodeMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.ExitCode;

class CheckMemoryCommandTest {

    private static final long GIGABYTE = 1024L * 1024 * 1024;

    @TempDir
    Path tempDir;

    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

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

        logAppender.start();
        logger().addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        logger().detachAppender(logAppender);
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(CheckMemoryCommand.class);
    }

    private List<String> warnings() {
        return logAppender.list.stream()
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
        assertThat(execute("--init-memory", value, "--max-memory", value)).isEqualTo(ExitCode.OK);
        assertThat(warnings()).isEmpty();
    }

    @Test
    void failsWhenInitialExceedsAvailable() {
        assertThat(execute("--init-memory", "8193M")).isEqualTo(ExitCode.SOFTWARE);
        assertThat(warnings()).singleElement().asString()
            .contains("Initial memory of 8193M exceeds the available memory of 8192 MB");
    }

    @Test
    void failsWhenMaximumExceedsTotal() {
        assertThat(execute("--max-memory", "1T")).isEqualTo(ExitCode.SOFTWARE);
        assertThat(warnings()).singleElement().asString()
            .contains("Maximum memory of 1T exceeds the total memory of 16384 MB");
    }

    @Test
    void onlyWarnsWhenMaximumExceedsAvailable() {
        assertThat(execute("--max-memory", "15872M")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).singleElement().asString()
            .contains("exceeds the currently available memory of 8192 MB");
    }

    @Test
    void onlyWarnsWhenMaximumLeavesLittleOutsideOfHeap() {
        assertThat(execute("--max-memory", "15873M")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).singleElement().asString()
            .contains("of the total 16384 MB for the memory needed outside of the heap");
    }

    @ParameterizedTest
    @ValueSource(strings = {"512MB", "99999999999G"})
    void rejectsInvalidValues(String value) {
        assertThat(execute("--max-memory=" + value)).isEqualTo(ExitCode.USAGE);
    }

    @Test
    void failsWhenInitialExceedsMaximum() {
        assertThat(execute("--init-memory", "4G", "--max-memory", "2G")).isEqualTo(ExitCode.SOFTWARE);
        assertThat(warnings()).singleElement().asString()
            .contains("Initial memory of 4G exceeds the maximum memory of 2G");
    }

    @Test
    void usesContainerLimit() {
        when(system.getTotalMemorySize()).thenReturn(4 * GIGABYTE);

        assertThat(execute("--init-memory", "1G", "--max-memory", "3G")).isEqualTo(ExitCode.OK);
        assertThat(execute("--max-memory", "75%")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).isEmpty();

        assertThat(execute("--max-memory", "4G")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).singleElement().asString().contains("leaves only 0 MB of the total 4096 MB");

        assertThat(execute("--max-memory", "5G")).isEqualTo(ExitCode.SOFTWARE);
    }

    @Test
    void doesNotWarnAboutMaximumWhenNotSet() {
        when(system.getTotalMemorySize()).thenReturn(GIGABYTE / 4);

        assertThat(execute("--init-memory", "128M")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).isEmpty();
    }

    @Test
    void usesMemoryTolerance() {
        assertThat(execute("--max-memory", "15G", "--memory-tolerance", "1G")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).singleElement().asString().contains("exceeds the currently available memory");

        logAppender.list.clear();
        assertThat(execute("--max-memory", "15G", "--memory-tolerance", "2G")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).singleElement().asString().contains("leaves only 1024 MB of the total 16384 MB");

        logAppender.list.clear();
        assertThat(execute("--max-memory", "15873M", "--memory-tolerance", "")).isEqualTo(ExitCode.OK);
        assertThat(warnings()).singleElement().asString().contains("leaves only 511 MB of the total 16384 MB");
    }

    @Test
    void usesFreeMemoryWhenNotOnLinux() {
        command.memInfo = tempDir.resolve("missing");
        when(system.getFreeMemorySize()).thenReturn(2 * GIGABYTE);

        assertThat(execute("--init-memory", "2G")).isEqualTo(ExitCode.OK);
        assertThat(execute("--init-memory", "3G")).isEqualTo(ExitCode.SOFTWARE);
    }
}
