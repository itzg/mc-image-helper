package me.itzg.helpers.singles;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import me.itzg.helpers.errors.InvalidParameterException;
import picocli.CommandLine.Command;
import picocli.CommandLine.ExitCode;
import picocli.CommandLine.Option;

@Command(name = "check-memory", description = "Checks that the requested memory fits into the available memory")
@Slf4j
public class CheckMemoryCommand implements Callable<Integer> {

    private static final Pattern PERCENTAGE = Pattern.compile("\\d+(\\.\\d+)?\\s*%");
    private static final Pattern MEMORY_SIZE = Pattern.compile("\\d+[KMGT]?");
    private static final String DEFAULT_TOLERANCE = "512M";

    @Option(names = {"-h", "--help"}, usageHelp = true, description = "Show this usage and exit")
    boolean showHelp;

    @Option(names = "--init-memory", paramLabel = "SIZE", description = "Initial heap size, such as 512M, 4G, or 50%%")
    String initMemory;

    @Option(names = "--max-memory", paramLabel = "SIZE", description = "Maximum heap size, such as 512M, 4G, or 75%%")
    String maxMemory;

    @Option(names = "--memory-tolerance", paramLabel = "SIZE", defaultValue = DEFAULT_TOLERANCE,
        description = "Memory to leave for the JVM outside of the heap, such as 512M or 10%%"
            + "%nDefault is ${DEFAULT-VALUE}")
    String memoryTolerance;

    // visible for tests so they can provide their own values
    OperatingSystemMXBean system = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    Path memInfo = Path.of("/proc/meminfo");

    @Override
    public Integer call() throws Exception {
        // this already considers the memory limit of a container
        final long total = system.getTotalMemorySize();
        final long available = Math.min(readAvailableMemory(), total);

        final long init = parseBytes(initMemory, total);
        final long max = parseBytes(maxMemory, total);
        final long tolerance = parseBytes(memoryTolerance.isBlank() ? DEFAULT_TOLERANCE : memoryTolerance, total);

        final boolean initFits = checkInitial(init, max, available);
        final boolean maxFits = checkMaximum(max, total, available, tolerance);
        return (initFits && maxFits) ? ExitCode.OK : ExitCode.SOFTWARE;
    }

    private boolean checkInitial(long init, long max, long available) {
        if (max > 0 && init > max) {
            log.warn("Initial memory of {} exceeds the maximum memory of {}", initMemory, maxMemory);
            return false;
        }
        if (init > available) {
            log.warn("Initial memory of {} exceeds the available memory of {} MB", initMemory, toMegabytes(available));
            return false;
        }
        return true;
    }

    private boolean checkMaximum(long max, long total, long available, long tolerance) {
        if (max > total) {
            log.warn("Maximum memory of {} exceeds the total memory of {} MB", maxMemory, toMegabytes(total));
            return false;
        }

        // the rest might still work out, so only warn about those
        if (max > 0 && total - max < tolerance) {
            log.warn("Maximum memory of {} leaves only {} MB of the total {} MB for the memory needed outside of the heap",
                maxMemory, toMegabytes(total - max), toMegabytes(total));
        }
        else if (max > available) {
            log.warn("Maximum memory of {} exceeds the currently available memory of {} MB and might run out later",
                maxMemory, toMegabytes(available));
        }
        return true;
    }

    private static long parseBytes(String value, long total) {
        // scripts may pass along an unset variable as an empty value
        if (value == null || value.isBlank()) {
            return 0;
        }

        final String text = value.trim().toUpperCase();
        if (PERCENTAGE.matcher(text).matches()) {
            // the JVM also applies percentages to the total memory rather than what is currently free
            final double percentage = Double.parseDouble(text.substring(0, text.length() - 1));
            return (long) (total * percentage / 100);
        }
        if (!MEMORY_SIZE.matcher(text).matches()) {
            throw new InvalidParameterException(
                "Invalid memory size " + value + ", expected a value like 512M, 4G, or 75%"
            );
        }

        final char unit = text.charAt(text.length() - 1);
        final String digits = Character.isDigit(unit) ? text : text.substring(0, text.length() - 1);
        final long scale = switch (unit) {
            case 'K' -> 1024L;
            case 'M' -> 1024L * 1024;
            case 'G' -> 1024L * 1024 * 1024;
            case 'T' -> 1024L * 1024 * 1024 * 1024;
            default -> 1;
        };

        try {
            return Math.multiplyExact(Long.parseLong(digits), scale);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new InvalidParameterException("Memory size " + value + " is too large", e);
        }
    }

    private long readAvailableMemory() throws IOException {
        // on Linux, the free memory does not include caches that can be reclaimed, but MemAvailable does
        if (Files.exists(memInfo)) {
            for (String line : Files.readAllLines(memInfo)) {
                if (line.startsWith("MemAvailable:")) {
                    return Long.parseLong(line.replaceAll("\\D", "")) * 1024;
                }
            }
        }
        return system.getFreeMemorySize();
    }

    private static long toMegabytes(long bytes) {
        return bytes / 1024 / 1024;
    }
}
