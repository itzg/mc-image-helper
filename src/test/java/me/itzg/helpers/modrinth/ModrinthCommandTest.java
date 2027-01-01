package me.itzg.helpers.modrinth;

import static com.github.stefanbirkner.systemlambda.SystemLambda.tapSystemErrNormalized;
import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.extension.responsetemplating.ResponseTemplateTransformer;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.Consumer;
import me.itzg.helpers.LatchingExecutionExceptionHandler;
import me.itzg.helpers.errors.InvalidParameterException;
import me.itzg.helpers.json.ObjectMappers;
import me.itzg.helpers.modrinth.ModrinthCommand.DownloadDependencies;
import me.itzg.helpers.modrinth.model.Project;
import me.itzg.helpers.modrinth.model.ProjectType;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.RandomStringUtils;
import org.assertj.core.api.AbstractPathAssert;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import picocli.CommandLine.ExitCode;

@SuppressWarnings({"CodeBlock2Expr", "SameParameterValue"})
class ModrinthCommandTest {

    public static final String PROJECT_ID_GLITCHCORE = "s3dmwKy5";
    public static final String PROJECT_ID_BIOMES_O_PLENTY = "YPm4arUa";
    final ObjectMapper objectMapper = ObjectMappers.defaultMapper();

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance()
        .options(wireMockConfig()
            .dynamicPort()
            .usingFilesUnderClasspath("ModrinthCommandTest")
            .extensions(new ResponseTemplateTransformer(false))
        )
        .configureStaticDsl(true)
        .build();

    private final RandomStringUtils randomStringUtils = RandomStringUtils.insecure();

    @Test
    void commaNewlineDelimited(@TempDir Path tempDir) {
        setupStubs();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.19.2",
                "--loader", "fabric",
                "--projects", "fabric-api, \n"
                    + "cloth-config"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);

        assertThat(tempDir.resolve("mods/fabric-api-0.76.1+1.19.2.jar")).exists();
        assertThat(tempDir.resolve("mods/cloth-config-8.3.103-fabric.jar")).exists();
    }

    @Test
    void whitespaceDelimited(@TempDir Path tempDir) {
        setupStubs();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.19.2",
                "--loader", "fabric",
                "--projects", "fabric-api cloth-config"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);

        assertThat(tempDir.resolve("mods/fabric-api-0.76.1+1.19.2.jar")).exists();
        assertThat(tempDir.resolve("mods/cloth-config-8.3.103-fabric.jar")).exists();
    }

    @Test
    void newlineDelimited(@TempDir Path tempDir) {
        setupStubs();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.19.2",
                "--loader", "fabric",
                "--projects", "fabric-api\n"
                    + "cloth-config"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);

        assertThat(tempDir.resolve("mods/fabric-api-0.76.1+1.19.2.jar")).exists();
        assertThat(tempDir.resolve("mods/cloth-config-8.3.103-fabric.jar")).exists();
    }

    @ParameterizedTest
    @EnumSource(value = ModrinthCommand.DownloadDependencies.class)
    void downloadsOnlyRequestedDependencyTypes(ModrinthCommand.DownloadDependencies downloadDependencies, @TempDir Path tempDir) {
        final String projectId = randomAlphanumeric(6);
        final String projectSlug = randomAlphabetic(5);
        final String versionId = randomAlphanumeric(6);
        final String requiredDepProjectId = randomAlphanumeric(6);
        final String requiredVersionId = randomAlphanumeric(6);
        final String optionalDepProjectId = randomAlphanumeric(6);
        final String optionalVersionId = randomAlphanumeric(6);

        stubProjectBulkRequest(projectId, projectSlug);

        stubProjectVersionRequestForOne(projectId, versionId, deps -> {
            deps.addObject()
                .put("project_id", requiredDepProjectId)
                .put("dependency_type", "required");
            deps.addObject()
                .put("project_id", optionalDepProjectId)
                .put("dependency_type", "optional");
        });
        stubProjectVersionRequestForOne(requiredDepProjectId, requiredVersionId, deps -> {});
        stubProjectVersionRequestForOne(optionalDepProjectId, optionalVersionId, deps -> {});

        stubAnyDownload();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.21.1",
                "--loader", "paper",
                "--projects", projectId,
                "--download-dependencies", downloadDependencies.name()
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);

        assertVersionFile(tempDir, versionId).exists();
        verify(projectVersionsRequest(projectId));
        if (downloadDependencies == DownloadDependencies.REQUIRED) {
            assertVersionFile(tempDir, requiredVersionId).exists();
            assertVersionFile(tempDir, optionalVersionId).doesNotExist();
            verify(projectVersionsRequest(requiredDepProjectId));
            verify(0, projectVersionsRequest(optionalDepProjectId));
        }
        else if (downloadDependencies == DownloadDependencies.OPTIONAL) {
            assertVersionFile(tempDir, requiredVersionId).exists();
            assertVersionFile(tempDir, optionalVersionId).exists();
            verify(projectVersionsRequest(optionalDepProjectId));
        }
        else {
            assertVersionFile(tempDir, requiredVersionId).doesNotExist();
            assertVersionFile(tempDir, optionalVersionId).doesNotExist();
            verify(0, projectVersionsRequest(requiredDepProjectId));
            verify(0, projectVersionsRequest(optionalDepProjectId));
        }
    }

    private String randomAlphanumeric(int n) {
        return randomStringUtils.nextAlphanumeric(n);
    }

    @SuppressWarnings("SameParameterValue")
    private String randomAlphabetic(int n) {
        return randomStringUtils.nextAlphabetic(n);
    }

    @Test
    void failsWhenNoDependenciesForModLoader(@TempDir Path tempDir) throws JsonProcessingException {
        final String projectId = randomAlphanumeric(6);
        final String projectSlug = randomAlphabetic(5);
        final String versionId = randomAlphanumeric(6);
        final String requiredDepProjectId = randomAlphanumeric(6);

        stubProjectBulkRequest(projectId, projectSlug);

        stubProjectVersionRequestForOne(projectId, versionId, deps ->
            deps.addObject()
            .put("project_id", requiredDepProjectId)
            .put("dependency_type", "required")
        );
        stubVersionRequestEmptyResponse(requiredDepProjectId, "paper");
        stubVersionRequestEmptyResponse(requiredDepProjectId, "spigot");
        stubGetProject(requiredDepProjectId, new Project().setProjectType(ProjectType.resourcepack));

        stubAnyDownload();

        final LatchingExecutionExceptionHandler executionExceptionHandler = new LatchingExecutionExceptionHandler();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .setExecutionExceptionHandler(executionExceptionHandler)
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.21.1",
                "--loader", "paper",
                "--projects", projectId,
                "--download-dependencies", DownloadDependencies.REQUIRED.name()
            );

        assertThat(exitCode).isNotEqualTo(ExitCode.OK);

        assertThat(executionExceptionHandler.getExecutionException())
            .isInstanceOf(InvalidParameterException.class)
            .hasCauseInstanceOf(NoFilesAvailableException.class);
    }

    @Test
    void errorWhenNoApplicableVersion(@TempDir Path tempDir) {
        stubFor(
            get(urlPathMatching("/v2/projects"))
                .withQueryParam("ids", equalTo("[\"geyser\"]"))
                .willReturn(aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBodyFile("bulk-geyser.json")
                )
        );
        stubFor(
            get(urlPathMatching("/v2/project/wKkoqHrH/version"))
                .withQueryParam("loaders", equalTo("[\"fabric\"]"))
                .withQueryParam("game_versions", equalTo("[\"1.20.4\"]"))
                .willReturn(aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBodyFile("project-geyser-only-betas.json")
                )
        );

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.20.4",
                "--loader", "fabric",
                "--projects", "geyser"
            );

        assertThat(exitCode).isNotEqualTo(ExitCode.OK);
    }

    @Test
    void handlesNotExistentVersionId(@TempDir Path tempDir) throws Exception {
        stubFor(
            get(urlPathMatching("/v2/projects"))
                .withQueryParam("ids", equalTo("[\"lithium\"]"))
                .willReturn(aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBodyFile("bulk-lithium.json")
                )
        );

        stubFor(
            get(urlPathMatching("/v2/version/vWYoZjBF"))
                .willReturn(aResponse()
                    .withStatus(404)
                )
        );

        final String out = tapSystemErrNormalized(() -> {
            final int exitCode = new CommandLine(
                new ModrinthCommand()
            )
                .execute(
                    "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                    "--output-directory", tempDir.toString(),
                    "--game-version", "1.21.5",
                    "--loader", "fabric",
                    "--projects", "lithium:vWYoZjBF"
                );

            assertThat(exitCode).isNotEqualTo(ExitCode.OK);
        });

        assertThat(out)
            .contains("InvalidParameterException")
            .contains("Version vWYoZjBF does not exist");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void handlesDatapacksSpecificVersion(boolean absoluteWorldDir, @TempDir Path tempDir) {
        final String projectId = randomAlphanumeric(6);
        final String projectSlug = randomAlphabetic(5);
        final String versionId = randomAlphanumeric(8 /*versionId's must have len 8*/);
        final String worldDir = "world-"+randomAlphabetic(5);

        stubProjectBulkRequest(projectId, projectSlug);

        final ObjectNode versionNode = objectMapper.createObjectNode()
            .put("id", versionId)
            .put("project_id", projectId)
            .put("version_type", "release");
        versionNode.putArray("loaders").add("datapack");
        versionNode.putArray("files")
            .addObject()
            .put("url", wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/" + versionId + ".zip")
            .put("filename", versionId + ".zip");
        versionNode.putArray("dependencies");

        stubFor(get(urlPathEqualTo("/v2/version/" + versionId))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(versionNode)
            )
        );

        stubFor(get(urlPathMatching("/cdn/" + versionId + ".zip"))
            .willReturn(aResponse()
                .withBody("content of zip")
                .withHeader("Content-Type", "application/zip")
            )
        );

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--world-directory",
                absoluteWorldDir ?
                    tempDir.resolve(worldDir).toString()
                    : worldDir,
                "--game-version", "1.21.1",
                "--loader", "paper",
                "--projects", String.format("datapack:%s:%s", projectId, versionId)
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);

        assertThat(tempDir.resolve(worldDir).resolve("datapacks").resolve(versionId + ".zip"))
            .exists()
            .hasContent("content of zip");
    }

    @Test
    void handlesDatapacksLatestVersion(@TempDir Path tempDir) {
        final String projectId = randomAlphanumeric(6);
        final String projectSlug = randomAlphabetic(5);
        final String versionId = randomAlphanumeric(8 /*versionId's must have len 8*/);
        final String worldDir = "world-"+randomAlphabetic(5);

        stubProjectBulkRequest(projectId, projectSlug);

        final ArrayNode versionsResp = objectMapper.createArrayNode();
        final ObjectNode versionNode = versionsResp.addObject()
            .put("id", versionId)
            .put("project_id", projectId)
            .put("version_type", "release");
        versionNode.putArray("loaders").add("datapack");
        versionNode.putArray("files")
            .addObject()
            .put("url", wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/" + versionId + ".zip")
            .put("filename", versionId + ".zip");
        versionNode.putArray("dependencies");

        stubFor(get(urlPathEqualTo("/v2/project/" + projectId + "/version"))
            .withQueryParam("loaders", equalTo("[\"datapack\"]"))
            .withQueryParam("game_versions", equalTo("[\"1.21.1\"]"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(versionsResp)
            )
        );

        stubFor(get(urlPathMatching("/cdn/" + versionId + ".zip"))
            .willReturn(aResponse()
                .withBody("content of zip")
                .withHeader("Content-Type", "application/zip")
            )
        );

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--world-directory", worldDir,
                "--game-version", "1.21.1",
                "--loader", "paper",
                "--projects", String.format("datapack:%s", projectId)
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);

        assertThat(tempDir.resolve(worldDir).resolve("datapacks").resolve(versionId + ".zip"))
            .exists()
            .hasContent("content of zip");
    }

    @Test
    void usingListingFile(@TempDir Path tempDir) throws Exception {
        setupStubs();

        final Path listingFile = Files.write(tempDir.resolve("listing.txt"),
            Arrays.asList(
                "fabric-api",
                "# This is a comment",
                "cloth-config",
                "",
                "# Another comment"
            )
        );

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.19.2",
                "--loader", "fabric",
                "--projects=@" + listingFile
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);

        assertThat(tempDir.resolve("mods/fabric-api-0.76.1+1.19.2.jar")).exists();
        assertThat(tempDir.resolve("mods/cloth-config-8.3.103-fabric.jar")).exists();
    }

    @Test
    void removesAllWhenEmpty(@TempDir Path tempDir) {
        setupStubs();

        {
            final int exitCode = new CommandLine(
                new ModrinthCommand()
            )
                .execute(
                    "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                    "--output-directory", tempDir.toString(),
                    "--game-version", "1.19.2",
                    "--loader", "fabric",
                    "--projects", "fabric-api,cloth-config"
                );

            assertThat(exitCode).isEqualTo(ExitCode.OK);

            assertThat(tempDir.resolve("mods/fabric-api-0.76.1+1.19.2.jar")).exists();
            assertThat(tempDir.resolve("mods/cloth-config-8.3.103-fabric.jar")).exists();
        }

        // now process an empty projects list to uninstall all
        {
            final int exitCode = new CommandLine(
                new ModrinthCommand()
            )
                .execute(
                    "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                    "--output-directory", tempDir.toString(),
                    "--game-version", "1.19.2",
                    "--loader", "fabric",
                    "--projects", ""
                );

            assertThat(exitCode).isEqualTo(ExitCode.OK);

            // assert files now do NOT exist
            assertThat(tempDir.resolve("mods/fabric-api-0.76.1+1.19.2.jar"))
                .doesNotExist();
            assertThat(tempDir.resolve("mods/cloth-config-8.3.103-fabric.jar"))
                .doesNotExist();
        }
    }

    @Test
    void ensureBetaDependencySkipped(@TempDir Path tempDir) {
        stubProjectBulkRequestMulti("biomes-o-plenty", PROJECT_ID_BIOMES_O_PLENTY);
        // biomes-o-plenty
        stubVersionRequest(PROJECT_ID_BIOMES_O_PLENTY, deps -> {
            addDependency(deps, "required",
                // glitchcore
                PROJECT_ID_GLITCHCORE, null);
        }, files -> {
            addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/YPm4arUa", "biomes-o-plenty-1.0.0.jar");
        });
        stubProjectVersionsRequest(PROJECT_ID_GLITCHCORE, "fabric", "1.21.1", versions -> {
            addProjectVersion(versions, "FsKFwxzd", PROJECT_ID_GLITCHCORE, "beta", new String[]{"fabric"},
                files -> {
                addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/FsKFwxzd", "glitchcore-1.1.0-alpha.jar");
            }, deps -> {});
            addProjectVersion(versions, "TsKFwxzd", PROJECT_ID_GLITCHCORE, "release", new String[]{"fabric"},
                files -> {
                addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/TsKFwxzd", "glitchcore-1.0.0.jar");
            }, deps -> {});
        });
        stubAnyDownload();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.21.1",
                "--loader", "fabric",
                "--download-dependencies", DownloadDependencies.REQUIRED.name(),
                "--projects",
                "biomes-o-plenty:YPm4arUa"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);
        assertThat(tempDir.resolve("mods/biomes-o-plenty-1.0.0.jar")).exists();
        verifyVersionRequest(PROJECT_ID_BIOMES_O_PLENTY);

        assertThat(tempDir.resolve("mods/biomes-o-plenty-1.0.0.jar")).exists();
        verifyProjectVersionsRequest(PROJECT_ID_GLITCHCORE, "fabric", "1.21.1");
    }

    @Test
    void ensureBetaDependencyDoesntMaskExplicitProject(@TempDir Path tempDir) {
        /*
         * bug: glitchcore was getting skipped since biomes-o-plenty depends on glitchcore, but only betas are available
         * inputs:
         *       Loader: fabric
         *       Minecraft version: 1.21.1
         *       MODRINTH_PROJECTS: |-
         *         biomes-o-plenty:YPm4arUa
         *         glitchcore:FsKFwxzd
         */

        stubProjectBulkRequestMulti("glitchcore", PROJECT_ID_GLITCHCORE, "biomes-o-plenty", PROJECT_ID_BIOMES_O_PLENTY);
        // glitchore
        stubVersionRequest("FsKFwxzd", deps -> {
        }, files -> {
            addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/"
                + PROJECT_ID_GLITCHCORE, "glitchcore-1.0.0.jar");
        });
        // biomes-o-plenty
        stubVersionRequest(PROJECT_ID_BIOMES_O_PLENTY, deps -> {
            addDependency(deps, "required", PROJECT_ID_GLITCHCORE, null);
        }, files -> {
            addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/" + PROJECT_ID_BIOMES_O_PLENTY, "biomes-o-plenty-1.0.0.jar");
        });
        stubAnyDownload();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.21.1",
                "--loader", "fabric",
                "--download-dependencies", DownloadDependencies.REQUIRED.name(),
                "--projects",
                    "biomes-o-plenty:YPm4arUa"
                    + ",glitchcore:FsKFwxzd"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);
        assertThat(tempDir.resolve("mods/glitchcore-1.0.0.jar")).exists();
        assertThat(tempDir.resolve("mods/biomes-o-plenty-1.0.0.jar")).exists();
    }

    @Test
    void skipsDependencyExpansionWhenNotExpandMarkerIsUsed(@TempDir Path tempDir) {
        final String projectId = "spAwnAn1";
        final String versionId = "spaWn001";
        final String qslProjectId = "qslD3p01";

        stubProjectBulkRequestMulti("spawn-animations", projectId);
        stubProjectVersionsRequest(projectId, "fabric", "1.21.1", versions -> {
            addProjectVersion(versions, versionId, projectId, "release", new String[]{"fabric"},
                files -> addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/" + versionId,
                    "spawn-animations-1.0.0.jar"),
                deps -> addDependency(deps, "required", qslProjectId, null));
        });
        stubAnyDownload();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.21.1",
                "--loader", "fabric",
                "--download-dependencies", DownloadDependencies.REQUIRED.name(),
                "--projects", "spawn-animations|"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);
        assertThat(tempDir.resolve("mods/spawn-animations-1.0.0.jar")).exists();
        verify(projectVersionsRequest(projectId));
        verify(0, projectVersionsRequest(qslProjectId));
    }

    @Test
    void handlesDependencyChain(@TempDir Path tempDir) {
        // such as Tech Reborn ──> requires RebornCore ──> requires Fabric API
        // techreborn(3eMENr4V) -> reborncore(3NCrJdj3) -> fabric-api(P7dR8mSH)
        // NOTE: normally techreborn (like most) depends on fabric-api, but for this test, we are going to make it depend on reborncore instead, which will then depend on fabric-api

        stubProjectBulkRequestMulti(
            "techreborn", "3eMENr4V"
        );
        stubProjectVersionsRequest("3eMENr4V", "fabric", "1.21.1", versions -> {
            addProjectVersion(versions, "3eMENr4V", "3eMENr4V", "release", new String[]{"fabric"},
                files -> {
                addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/3eMENr4V", "techreborn-1.0.0.jar");
            }, deps -> {
                addDependency(deps, "required", "3NCrJdj3", null);
            });
        });
        stubProjectVersionsRequest("3NCrJdj3", "fabric", "1.21.1", versions -> {
            addProjectVersion(versions, "3NCrJdj3", "3NCrJdj3", "release", new String[]{"fabric"},
                files -> {
                addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/3NCrJdj3", "reborncore-1.0.0.jar");
            }, deps -> {
                addDependency(deps, "required", "P7dR8mSH", null);
            });
        });
        stubProjectVersionsRequest("P7dR8mSH", "fabric", "1.21.1", versions -> {
            addProjectVersion(versions, "P7dR8mSH", "P7dR8mSH", "release", new String[]{"fabric"},
                files -> {
                addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/P7dR8mSH", "fabric-api-1.0.0.jar");
            }, deps -> {});
        });
        stubAnyDownload();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.21.1",
                "--loader", "fabric",
                "--download-dependencies", DownloadDependencies.REQUIRED.name(),
                "--projects",
                "techreborn"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);
        final Path modsDir = tempDir.resolve("mods");
        assertThat(modsDir.resolve("techreborn-1.0.0.jar")).exists();
        assertThat(modsDir.resolve("reborncore-1.0.0.jar")).exists();
        assertThat(modsDir.resolve("fabric-api-1.0.0.jar")).exists();
    }

    @Test
    void prefersBestVersionType(@TempDir Path tempDir) {
        stubProjectBulkRequestMulti("c2me-fabric", "VSNURh3q");
        stubProjectVersionsRequest("VSNURh3q", "fabric", "1.21.11", versions -> {
            addProjectVersion(versions, "vhn7vj66", "VSNURh3q", "alpha", new String[]{"fabric"},
                files -> {
                addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/vhn7vj66", "c2me-fabric-mc1.21.11-0.3.7+alpha.0.6.jar");
            }, deps -> {});
            addProjectVersion(versions, "olrVZpJd", "VSNURh3q", "release", new String[]{"fabric"},
                files -> {
                addFile(files, wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/olrVZpJd", "c2me-fabric-mc1.21.11-0.3.6.0.0.jar");
            }, deps -> {});
        });
        stubAnyDownload();

        final int exitCode = new CommandLine(
            new ModrinthCommand()
        )
            .execute(
                "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
                "--output-directory", tempDir.toString(),
                "--game-version", "1.21.11",
                "--loader", "fabric",
                "--download-dependencies", DownloadDependencies.REQUIRED.name(),
                "--projects",
                "c2me-fabric:alpha+"
            );

        assertThat(exitCode).isEqualTo(ExitCode.OK);
        final Path modsDir = tempDir.resolve("mods");
        assertThat(modsDir.resolve("c2me-fabric-mc1.21.11-0.3.6.0.0.jar")).exists();
    }

    @Test
    void redownloadsWhenChecksumMismatches(@TempDir Path tempDir) {
        stubChecksumProject("good content");
        stubFor(get("/cdn/checksum-mod.jar").inScenario("checksum")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withBody("corrupted content"))
            .willSetStateTo("corrupted")
        );
        stubFor(get("/cdn/checksum-mod.jar").inScenario("checksum")
            .whenScenarioStateIs("corrupted")
            .willReturn(aResponse().withBody("good content"))
        );

        final int exitCode = executeChecksumProject(tempDir);

        assertThat(exitCode).isEqualTo(ExitCode.OK);
        assertThat(tempDir.resolve("mods/checksum-mod.jar")).hasContent("good content");
        verify(2, getRequestedFor(urlPathEqualTo("/cdn/checksum-mod.jar")));
    }

    @Test
    void failsWhenChecksumKeepsMismatching(@TempDir Path tempDir) {
        stubChecksumProject("good content");
        stubFor(get("/cdn/checksum-mod.jar")
            .willReturn(aResponse().withBody("corrupted content"))
        );

        final int exitCode = executeChecksumProject(tempDir);

        assertThat(exitCode).isNotEqualTo(ExitCode.OK);
        assertThat(tempDir.resolve("mods/checksum-mod.jar")).doesNotExist();
        verify(2, getRequestedFor(urlPathEqualTo("/cdn/checksum-mod.jar")));
    }

    @Test
    void replacesExistingFileWithMismatchedChecksum(@TempDir Path tempDir) throws Exception {
        final Path existing = Files.createDirectories(tempDir.resolve("mods"))
            .resolve("checksum-mod.jar");
        Files.write(existing, "corrupted content".getBytes(StandardCharsets.UTF_8));

        stubChecksumProject("good content");
        stubFor(get("/cdn/checksum-mod.jar")
            .willReturn(aResponse().withBody("good content"))
        );

        final int exitCode = executeChecksumProject(tempDir, "--skip-existing");

        assertThat(exitCode).isEqualTo(ExitCode.OK);
        assertThat(existing).hasContent("good content");
        verify(1, getRequestedFor(urlPathEqualTo("/cdn/checksum-mod.jar")));
    }

    private void stubChecksumProject(String expectedContent) {
        stubProjectBulkRequestMulti("checksum-mod", "ChKsUm01");
        stubProjectVersionsRequest("ChKsUm01", "fabric", "1.21.1", versions -> {
            addProjectVersion(versions, "ChKsUmV1", "ChKsUm01", "release", new String[]{"fabric"},
                files -> {
                    final ObjectNode file = files.addObject()
                        .put("url", wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/checksum-mod.jar")
                        .put("filename", "checksum-mod.jar");
                    file.putObject("hashes")
                        .put("sha1", DigestUtils.sha1Hex(expectedContent))
                        .put("sha512", DigestUtils.sha512Hex(expectedContent));
                }, deps -> {});
        });
    }

    private int executeChecksumProject(Path tempDir, String... extraArgs) {
        final ArrayList<String> args = new ArrayList<>(Arrays.asList(
            "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
            "--output-directory", tempDir.toString(),
            "--game-version", "1.21.1",
            "--loader", "fabric",
            "--projects", "checksum-mod"
        ));
        args.addAll(Arrays.asList(extraArgs));

        return new CommandLine(new ModrinthCommand())
            .execute(args.toArray(new String[0]));
    }

    @NotNull
    private static RequestPatternBuilder projectVersionsRequest(String projectId) {
        return getRequestedFor(urlPathEqualTo("/v2/project/" + projectId + "/version"));
    }

    @Test
    void ignoreFailedUpgradesKeepsPreviousFilesWhenApiUnavailable(@TempDir Path tempDir) {
        final String projectId = randomAlphanumeric(6);
        final String versionId = randomAlphanumeric(6);
        installSingleProject(tempDir, projectId, versionId);

        wm.resetAll();
        stubFor(get(urlPathEqualTo("/v2/projects"))
            .willReturn(aResponse().withStatus(503))
        );

        assertThat(executeProjects(tempDir, projectId, "--ignore-failed-upgrades"))
            .isEqualTo(ExitCode.OK);

        assertVersionFile(tempDir, versionId).exists();
        assertThat(tempDir.resolve(".modrinth-manifest.json")).content().contains(versionId + ".jar");
    }

    @Test
    void ignoreFailedUpgradesRemovesFilesFromFailedRun(@TempDir Path tempDir) {
        final String projectA = randomAlphanumeric(6);
        final String projectB = randomAlphanumeric(6);
        final String versionA1 = randomAlphanumeric(6);
        final String versionB1 = randomAlphanumeric(6);
        final String versionA2 = randomAlphanumeric(6);
        final String versionB2 = randomAlphanumeric(6);

        stubProjectBulkRequestAnyOrder(projectA, projectB);
        stubProjectVersionRequestForOne(projectA, versionA1, deps -> {});
        stubProjectVersionRequestForOne(projectB, versionB1, deps -> {});
        stubAnyDownload();
        assertThat(executeProjects(tempDir, projectA + "," + projectB)).isEqualTo(ExitCode.OK);

        // both projects have newer versions, but the second download fails
        wm.resetAll();
        stubProjectBulkRequestAnyOrder(projectA, projectB);
        stubProjectVersionRequestForOne(projectA, versionA2, deps -> {});
        stubProjectVersionRequestForOne(projectB, versionB2, deps -> {});
        stubAnyDownload();
        stubFor(get(urlPathEqualTo("/cdn/" + versionB2))
            .willReturn(aResponse().withStatus(500))
        );

        assertThat(executeProjects(tempDir, projectA + "," + projectB, "--ignore-failed-upgrades"))
            .isEqualTo(ExitCode.OK);

        verify(getRequestedFor(urlPathEqualTo("/cdn/" + versionA2)));
        assertVersionFile(tempDir, versionA1).exists();
        assertVersionFile(tempDir, versionB1).exists();
        assertVersionFile(tempDir, versionA2).doesNotExist();
        assertVersionFile(tempDir, versionB2).doesNotExist();
    }

    @Test
    void failsWithoutIgnoreFailedUpgrades(@TempDir Path tempDir) {
        final String projectId = randomAlphanumeric(6);
        final String versionId = randomAlphanumeric(6);
        installSingleProject(tempDir, projectId, versionId);

        wm.resetAll();
        stubFor(get(urlPathEqualTo("/v2/projects"))
            .willReturn(aResponse().withStatus(503))
        );

        assertThat(executeProjects(tempDir, projectId)).isNotEqualTo(ExitCode.OK);
    }

    @Test
    void ignoreFailedUpgradesStillFailsWithoutPreviousInstall(@TempDir Path tempDir) {
        stubFor(get(urlPathEqualTo("/v2/projects"))
            .willReturn(aResponse().withStatus(503))
        );

        assertThat(executeProjects(tempDir, randomAlphanumeric(6), "--ignore-failed-upgrades"))
            .isNotEqualTo(ExitCode.OK);
    }

    @Test
    void ignoreFailedUpgradesStillFailsForInvalidProject(@TempDir Path tempDir) {
        final String projectId = randomAlphanumeric(6);
        final String versionId = randomAlphanumeric(6);
        installSingleProject(tempDir, projectId, versionId);

        // project no longer resolves
        wm.resetAll();
        stubFor(get(urlPathEqualTo("/v2/projects"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("[]")
            )
        );

        assertThat(executeProjects(tempDir, projectId, "--ignore-failed-upgrades"))
            .isNotEqualTo(ExitCode.OK);
    }

    private void stubProjectBulkRequestAnyOrder(String... projectIds) {
        final ArrayNode projectResp = objectMapper.createArrayNode();
        for (final String projectId : projectIds) {
            projectResp.addObject()
                .put("id", projectId)
                .put("slug", projectId)
                .put("project_type", "mod")
                .put("server_side", "required");
        }
        stubFor(get(urlPathEqualTo("/v2/projects"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(projectResp)
            )
        );
    }

    private void installSingleProject(Path tempDir, String projectId, String versionId) {
        stubProjectBulkRequest(projectId, projectId);
        stubProjectVersionRequestForOne(projectId, versionId, deps -> {});
        stubAnyDownload();

        assertThat(executeProjects(tempDir, projectId)).isEqualTo(ExitCode.OK);
        assertVersionFile(tempDir, versionId).exists();
    }

    private static int executeProjects(Path tempDir, String projects, String... extraArgs) {
        final ArrayList<String> args = new ArrayList<>(Arrays.asList(
            "--api-base-url", wm.getRuntimeInfo().getHttpBaseUrl(),
            "--output-directory", tempDir.toString(),
            "--game-version", "1.21.1",
            "--loader", "paper",
            "--projects", projects
        ));
        args.addAll(Arrays.asList(extraArgs));
        return new CommandLine(new ModrinthCommand()).execute(args.toArray(new String[0]));
    }

    @NotNull
    private static AbstractPathAssert<?> assertVersionFile(Path tempDir, String versionId) {
        return assertThat(tempDir.resolve("plugins").resolve(versionId + ".jar"));
    }

    private void stubProjectBulkRequest(String projectId, String projectSlug) {
        final ArrayNode projectResp = objectMapper.createArrayNode();
        projectResp
            .addObject()
            .put("id", projectId)
            .put("slug", projectSlug)
            .put("project_type", "mod")
            .put("server_side", "required");
        stubFor(get(urlPathEqualTo("/v2/projects"))
            .withQueryParam("ids", equalTo("[\"" + projectId + "\"]"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(projectResp)
            )
        );
    }

    /**
     * @param projectsSlugsIds pairs of project slug and id
     */
    private void stubProjectBulkRequestMulti(String... projectsSlugsIds) {
        final ArrayNode projectResp = objectMapper.createArrayNode();
        assertThat(projectsSlugsIds.length % 2).isEqualTo(0);
        final ArrayList<String> projects = new ArrayList<>();
        for (int i = 0; i < projectsSlugsIds.length; i +=2) {
            final String projectSlug = projectsSlugsIds[i];
            final String projectId = projectsSlugsIds[i+1];
            projects.add(projectSlug);
            projectResp
                .addObject()
                .put("id", projectId)
                .put("slug", projectSlug)
                .put("project_type", "mod")
                .put("server_side", "required");
        }
        stubFor(get(urlPathEqualTo("/v2/projects"))
            .withQueryParam("ids", equalTo("[\"" + String.join("\",\"", projects) + "\"]"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(projectResp)
            )
        );
    }

    private void stubGetProject(String projectIdOrSlug, Project project) throws JsonProcessingException {
        stubFor(get(urlPathEqualTo("/v2/project/"+projectIdOrSlug))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody(objectMapper.writeValueAsBytes(project))
            )
        );
    }

    private void stubProjectVersionRequestForOne(String projectId, String versionId, Consumer<ArrayNode> depsAdder) {
        final ArrayNode versionResp = objectMapper.createArrayNode();
        final ObjectNode versionNode = versionResp
            .addObject()
            .put("id", versionId)
            .put("project_id", projectId)
            .put("version_type", "release");
        versionNode.putArray("files")
            .addObject()
            .put("url", wm.getRuntimeInfo().getHttpBaseUrl() + "/cdn/" + versionId)
            .put("filename", versionId + ".jar");
        final ArrayNode dependenciesArray = versionNode.putArray("dependencies");
        depsAdder.accept(dependenciesArray);

        stubFor(get(urlPathEqualTo("/v2/project/" + projectId + "/version"))
            .withQueryParam("loaders", equalTo("[\"paper\"]"))
            .withQueryParam("game_versions", equalTo("[\"1.21.1\"]"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(versionResp)
            )
        );
    }

    private void stubProjectVersionsRequest(String projectId, String loader, String mcVersion, Consumer<ArrayNode> projectVersionAdder) {
        final ArrayNode versionResp = objectMapper.createArrayNode();
        projectVersionAdder.accept(versionResp);

        stubFor(get(urlPathEqualTo("/v2/project/" + projectId + "/version"))
            .withQueryParam("loaders", equalTo("[\"" + loader + "\"]"))
            .withQueryParam("game_versions", equalTo("[\"" + mcVersion + "\"]"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(versionResp)
            )
        );
    }

    private void addProjectVersion(ArrayNode projects, String versionId, String projectId, String versionType, String[] loaders,
        Consumer<ArrayNode> filesAdder, Consumer<ArrayNode> depsAdder) {
        final ObjectNode versionNode = projects.addObject()
            .put("id", versionId)
            .put("project_id", projectId)
            .put("version_type", versionType);
        final ArrayNode loadersArray = versionNode.putArray("loaders");
        for (String loader : loaders) {
            loadersArray.add(loader);
        }

        final ArrayNode files = versionNode.putArray("files");
        filesAdder.accept(files);

        final ArrayNode dependencies = versionNode.putArray("dependencies");
        depsAdder.accept(dependencies);
    }

    private void addDependency(ArrayNode deps, String dependencyType, String projectId, @Nullable String versionId) {
        final ObjectNode dep = deps.addObject();
        dep.put("dependency_type", dependencyType);
        dep.put("project_id", projectId);
        dep.put("version_id", versionId);
    }

    private void addFile(ArrayNode files, String url, String filename) {
        final ObjectNode file = files.addObject();
        file.put("url", url);
        file.put("filename", filename);
    }

    private void stubVersionRequest(String versionId, Consumer<ArrayNode> depsAdder, Consumer<ArrayNode> filesAdder) {
        final ObjectNode body = objectMapper.createObjectNode();
        final ArrayNode deps = body.putArray("dependencies");
        depsAdder.accept(deps);
        final ArrayNode files = body.putArray("files");
        filesAdder.accept(files);

        stubFor(get(urlPathEqualTo("/v2/version/" + versionId))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(body)
            )
        );
    }

    private void stubVersionRequestEmptyResponse(String projectId, String loader) {
        final ArrayNode versionResp = objectMapper.createArrayNode();

        stubFor(get(urlPathEqualTo("/v2/project/" + projectId + "/version"))
            .withQueryParam("loaders", equalTo("[\"" + loader + "\"]"))
            .withQueryParam("game_versions", equalTo("[\"1.21.1\"]"))
            .willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withJsonBody(versionResp)
            )
        );
    }

    private static void stubAnyDownload() {
        stubFor(get(urlPathMatching("/cdn/(.+)"))
            .willReturn(aResponse()
                .withBody("{{request.pathSegments.[1]}}")
                .withTransformers("response-template")
            )
        );
    }

    private static void setupStubs() {
        stubFor(
            get("/v2/projects?ids=%5B%22fabric-api%22%2C%22cloth-config%22%5D")
                .willReturn(aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBodyFile("modrinth-projects-fabric-api-cloth-config.json")
                )
        );
        stubFor(
            get("/v2/project/P7dR8mSH/version?loaders=%5B%22fabric%22%5D&game_versions=%5B%221.19.2%22%5D")
                .willReturn(
                    aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBodyFile("modrinth-project-version-fabric-api.json")
                        .withTransformers("response-template")
                )
        );
        stubFor(
            get("/v2/project/9s6osm5g/version?loaders=%5B%22fabric%22%5D&game_versions=%5B%221.19.2%22%5D")
                .willReturn(
                    aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBodyFile("modrinth-project-version-cloth-config.json")
                        .withTransformers("response-template")
                )
        );
        stubFor(
            get(urlPathMatching("/cdn/data/[^/]+/versions/[^/]+/(.+\\.jar)"))
                .willReturn(
                    aResponse()
                        .withHeader("Content-Type", "application/java-archive")
                        .withBody("{{request.pathSegments.[5]}}")
                        .withTransformers("response-template")
                )
        );
    }

    private static void verifyProjectVersionsRequest(String projectId, String loader, String mcVersion) {
        verify(exactly(1), getRequestedFor(urlPathEqualTo("/v2/project/" + projectId + "/version"))
            .withQueryParam("loaders", equalTo("[\"" + loader + "\"]"))
            .withQueryParam("game_versions", equalTo("[\"" + mcVersion + "\"]"))
        );
    }

    private static void verifyVersionRequest(String versionId) {
        verify(exactly(1), getRequestedFor(urlPathEqualTo("/v2/version/" + versionId)));
    }

}
