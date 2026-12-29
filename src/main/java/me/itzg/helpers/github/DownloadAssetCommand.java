package me.itzg.helpers.github;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import me.itzg.helpers.errors.InvalidParameterException;
import me.itzg.helpers.http.Fetch;
import me.itzg.helpers.http.SharedFetch;
import me.itzg.helpers.http.SharedFetchArgs;
import picocli.CommandLine;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

// download-latest-asset is retained as an alias since that was the
// command name before selecting a specific release was supported
@Command(name = "download-asset", aliases = "download-latest-asset",
    description = "From the latest or a given release, downloads the first matching asset, and outputs the downloaded filename"
)
@Slf4j
public class DownloadAssetCommand implements Callable<Integer> {

    String organization;
    String repo;

    @Option(names = "--name-pattern")
    Pattern namePattern;

    @Option(names = "--release-tag",
        description = "The release tag to download from, otherwise the latest release")
    String releaseTag;

    @Option(names = "--output-directory", defaultValue = ".")
    Path outputDirectory;

    @Option(names = {"--skip-up-to-date", "-z"}, defaultValue = "false",
        description = "Skips a download when the destination file is already up to date."
            + "%nThe remote server is queried with If-Modified-Since request header"
            + "%nand checks Last-Modified response header."
            + "%nIf enabled, then --skip-existing is ignored."
    )
    boolean skipUpToDate;

    // fallbackValue=true so `--skip-existing` stays true; picocli otherwise inverts flags whose default is true
    @Option(names = "--skip-existing", defaultValue = "true", fallbackValue = "true",
        description = "Keep an existing file with the asset's name instead of downloading it again"
            + "%nDefault: ${DEFAULT-VALUE}. Use --skip-existing=false when the asset name is the same in every release"
    )
    boolean skipExisting;

    @ParentCommand
    GithubCommands parent;

    @Parameters(arity = "1", paramLabel = "org/repo")
    public void setOrgRepo(String input) {
        final String[] parts = input.split("/", 2);
        if (parts.length != 2) {
            throw new InvalidParameterException("org/repo needs to be slash delimited");
        }
        this.organization = parts[0];
        this.repo = parts[1];
    }

    @ArgGroup(exclusive = false)
    SharedFetchArgs sharedFetchArgs = new SharedFetchArgs();

    @Override
    public Integer call() throws Exception {

        try (SharedFetch sharedFetch = Fetch.sharedFetch("github download-asset", sharedFetchArgs.options())) {

            final GithubClient client = new GithubClient(sharedFetch, parent.getApiBaseUrl(), parent.getToken());
            final Path result = client.downloadAsset(organization, repo, releaseTag, namePattern, outputDirectory,
                    skipExisting, skipUpToDate
                )
                .block();

            if (result == null) {
                log.error("Unable to locate {} release, matching asset from {}/{}",
                    releaseTag != null ? releaseTag : "latest", organization, repo);
                return CommandLine.ExitCode.USAGE;
            }
            else {
                System.out.println(result);
            }
        }

        return CommandLine.ExitCode.OK;
    }
}
