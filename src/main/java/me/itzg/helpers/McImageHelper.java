package me.itzg.helpers;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.Enumeration;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Attributes.Name;
import java.util.jar.Manifest;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import me.itzg.helpers.assertcmd.AssertCommand;
import me.itzg.helpers.cleanroom.InstallCleanroomCommand;
import me.itzg.helpers.curseforge.CurseForgeFilesCommand;
import me.itzg.helpers.curseforge.InstallCurseForgeCommand;
import me.itzg.helpers.errors.ExceptionHandler;
import me.itzg.helpers.errors.ExitCodeMapper;
import me.itzg.helpers.fabric.InstallFabricLoaderCommand;
import me.itzg.helpers.files.IniPathCommand;
import me.itzg.helpers.files.ManifestFilesCommand;
import me.itzg.helpers.files.TomlPathCommand;
import me.itzg.helpers.files.YamlPathCommand;
import me.itzg.helpers.files.archive.ArchiveCommand;
import me.itzg.helpers.find.FindCommand;
import me.itzg.helpers.forge.InstallForgeCommand;
import me.itzg.helpers.forge.InstallNeoForgeCommand;
import me.itzg.helpers.get.GetCommand;
import me.itzg.helpers.github.GithubCommands;
import me.itzg.helpers.hangar.HangarCommand;
import me.itzg.helpers.modrinth.InstallModrinthModpackCommand;
import me.itzg.helpers.modrinth.ModrinthCommand;
import me.itzg.helpers.modrinth.VersionFromModrinthProjectsCommand;
import me.itzg.helpers.mvn.MavenDownloadCommand;
import me.itzg.helpers.oci.InstallOciPackCommand;
import me.itzg.helpers.packwiz.InstallPackwizModpackCommand;
import me.itzg.helpers.paper.InstallPaperCommand;
import me.itzg.helpers.patch.PatchCommand;
import me.itzg.helpers.properties.SetPropertiesCommand;
import me.itzg.helpers.purpur.InstallPurpurCommand;
import me.itzg.helpers.quilt.InstallQuiltCommand;
import me.itzg.helpers.singles.Asciify;
import me.itzg.helpers.singles.CheckMemoryCommand;
import me.itzg.helpers.singles.HasFeatureCommand;
import me.itzg.helpers.singles.HashCommand;
import me.itzg.helpers.singles.NetworkInterfacesCommand;
import me.itzg.helpers.singles.TestLoggingCommand;
import me.itzg.helpers.sync.InterpolateCommand;
import me.itzg.helpers.sync.MultiCopyCommand;
import me.itzg.helpers.sync.Sync;
import me.itzg.helpers.sync.SyncAndInterpolate;
import me.itzg.helpers.users.ManageUsersCommand;
import me.itzg.helpers.vanilla.InstallVanillaCommand;
import me.itzg.helpers.vanillatweaks.VanillaTweaksCommand;
import me.itzg.helpers.versions.CompareVersionsCommand;
import me.itzg.helpers.versions.JavaReleaseCommand;
import me.itzg.helpers.versions.ResolveMinecraftVersionCommand;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.ITypeConverter;
import picocli.CommandLine.IVersionProvider;
import picocli.CommandLine.Option;

@Command(name = "mc-image-helper",
    versionProvider = McImageHelper.AppVersionProvider.class,
    sortSynopsis = false,
    subcommands = {
        ArchiveCommand.class,
        Asciify.class,
        AssertCommand.class,
        CheckMemoryCommand.class,
        CompareVersionsCommand.class,
        CurseForgeFilesCommand.class,
        FindCommand.class,
        GetCommand.class,
        GithubCommands.class,
        HangarCommand.class,
        HashCommand.class,
        HasFeatureCommand.class,
        IniPathCommand.class,
        InstallCurseForgeCommand.class,
        InstallFabricLoaderCommand.class,
        InstallForgeCommand.class,
        InstallCleanroomCommand.class,
        InstallModrinthModpackCommand.class,
        InstallNeoForgeCommand.class,
        InstallOciPackCommand.class,
        InstallPackwizModpackCommand.class,
        InstallPaperCommand.class,
        InstallPurpurCommand.class,
        InstallQuiltCommand.class,
        InstallVanillaCommand.class,
        InterpolateCommand.class,
        JavaReleaseCommand.class,
        ManageUsersCommand.class,
        ManifestFilesCommand.class,
        MavenDownloadCommand.class,
        ModrinthCommand.class,
        MultiCopyCommand.class,
        NetworkInterfacesCommand.class,
        PatchCommand.class,
        ResolveMinecraftVersionCommand.class,
        SetPropertiesCommand.class,
        ShowAllSubcommandUsage.class,
        Sync.class,
        SyncAndInterpolate.class,
        TestLoggingCommand.class,
        TomlPathCommand.class,
        VanillaTweaksCommand.class,
        VersionFromModrinthProjectsCommand.class,
        YamlPathCommand.class
    }
)
@Slf4j
public class McImageHelper {

    //language=RegExp
    public static final String OPTION_SPLIT_COMMAS = "\\s*,\\s*";
    //language=RegExp
    public static final String SPLIT_COMMA_NL = "\\n|\\s*,\\s*";
    public static final String SPLIT_SYNOPSIS_COMMA_NL = ",|<nl>";
    //language=RegExp
    public static final String VERSION_REGEX = "\\d+(\\.\\d+)+";

    @Option(names = {"-h",
        "--help"}, order = 0, usageHelp = true, description = "Show this usage and exit")
    boolean showHelp;

    @Option(names = {"-V", "--version"}, order = 2, versionHelp = true)
    boolean showVersion;

    @SuppressWarnings("unused") // processed by setters
    @ArgGroup
    LoggingOptions loggingOptions = new LoggingOptions();

    static class LoggingOptions {

        @Option(names = "--debug", order = 0, description = "Enable debug output."
            + " Can also set environment variables DEBUG_HELPER or DEBUG",
            defaultValue = "${env:DEBUG_HELPER:-${env:DEBUG}}")
        void setDebug(boolean enabled) {
            setLevel(enabled, Level.DEBUG);
        }

        @Option(names = "--logging", order = 1,
            description = "Set logging to specific level.\nValid values: ${COMPLETION-CANDIDATES}",
            defaultValue = "${env:HELPER_LOGGING_LEVEL}",
            converter = LogbackLevelConverter.class
        )
        void setLoggingLevel(Level level) {
            setLevel(true, level);
        }

        private final static Set<String> LOGGERS_TO_TRACE = Set.of(
            "org.apache.hc.client5.http",
            "reactor.netty.http.client.HttpClient",
            "io.netty.handler.ssl"
        );

        private static void setLevel(boolean enabled, Level level) {
            ((Logger) LoggerFactory.getLogger("me.itzg.helpers")).setLevel(
                enabled ? level : Level.INFO);
            if (Level.TRACE.isGreaterOrEqual(level)) {
                LOGGERS_TO_TRACE.forEach(loggerName -> ((Logger) LoggerFactory.getLogger(loggerName)).setLevel(
                    enabled ? level : Level.INFO));
            }
        }

    }


    @Option(names = {"-s", "--silent"}, order = 1, description = "Don't output logs even if there's an error")
    @Getter
    boolean silent;

    @Getter
    private static String version = "unknown";

    /**
     * Fall-back if the project URL isn't found in the manifest. This is used for the user-agent string.
     */
    private static String projectUrl = "https://github.com/itzg/mc-image-helper";

    public static void main(String[] args) {
        final McImageHelper rootCommand = new McImageHelper();
        try {
            version = McImageHelper.loadVersion();
        } catch (IOException e) {
            log.error("Failed to load version", e);
            System.exit(1);
        }

        System.exit(
            new CommandLine(rootCommand)
                .setExitCodeExceptionMapper(new ExitCodeMapper())
                .setExecutionExceptionHandler(new ExceptionHandler(rootCommand))
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute(args)
        );
    }

    private static String loadVersion() throws IOException {
        final Enumeration<URL> resources = McImageHelper.class.getClassLoader().getResources("META-INF/MANIFEST.MF");
        while (resources.hasMoreElements()) {
            final URL url = resources.nextElement();
            try (InputStream inputStream = url.openStream()) {
                final Manifest manifest = new Manifest(inputStream);
                final Attributes attributes = manifest.getMainAttributes();
                if ("mc-image-helper".equals(attributes.getValue(Name.IMPLEMENTATION_TITLE))) {
                    final String manifestProjectUrl = attributes.getValue("Project-URL");
                    if (manifestProjectUrl != null && !manifestProjectUrl.isBlank()) {
                        projectUrl = manifestProjectUrl;
                    }
                    final String manifestVersion = attributes.getValue(Name.IMPLEMENTATION_VERSION);
                    return manifestVersion != null && !manifestVersion.isBlank() ? manifestVersion : "unknown";
                }
            }
        }
        return "unknown";
    }

    /**
     * Returns the user-agent string for this application declaring
     * product, product-version, and comment.
     *
     * @param command the command being executed
     * @return the user-agent string
     */
    public static String userAgent(String command) {
        return userAgent(command, version, projectUrl);
    }

    static String userAgent(String command, String version, String projectUrl) {
        final String agentVersion;
        if (version != null && version.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
            agentVersion = version;
        } else {
            log.warn("Version '{}' is not a valid HTTP product version; using 'unknown' in User-Agent", version);
            agentVersion = "unknown";
        }
        return String.format("mc-image-helper/%s (%s; cmd=%s)", agentVersion, projectUrl,
            command != null ? command : "unspecified");
    }

    public static class AppVersionProvider implements IVersionProvider {

        @Override
        public String[] getVersion() {

            return new String[]{
                "${COMMAND-FULL-NAME}",
                version
            };
        }
    }

    private static class LogbackLevelConverter implements ITypeConverter<Level> {

        @Override
        public Level convert(String value) {
            return Level.toLevel(value);
        }
    }

}
