package me.itzg.helpers.env;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import me.itzg.helpers.env.Interpolator.Result;
import me.itzg.helpers.errors.InvalidParameterException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class InterpolatorTest {

    @Mock
    EnvironmentVariablesProvider varProvider;

    @Test
    void typicalReplacements() throws IOException {
        when(varProvider.get("CFG_VAR_FILE"))
            .thenReturn(null);
        when(varProvider.get("CFG_VAR"))
            .thenReturn("new-value");

        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");
        final Result<String> result = interpolator.interpolate("${IGNORE_THIS}\n${CFG_VAR}\n");
        assertThat(result.getContent())
            .isEqualTo("${IGNORE_THIS}\nnew-value\n");
        assertThat(result.getReplacementCount()).isEqualTo(1);
    }

    @Test
    void interpolateToValueWithDollarSign() throws IOException {
        when(varProvider.get("CFG_HAS_DOLLAR_VALUE_FILE"))
            .thenReturn(null);
        when(varProvider.get("CFG_HAS_DOLLAR_VALUE"))
            .thenReturn("$(SOME_VALUE)");

        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");
        final Result<String> result = interpolator.interpolate("Interpolate this: ${CFG_HAS_DOLLAR_VALUE}");
        assertThat(result.getContent())
            .isEqualTo("Interpolate this: $(SOME_VALUE)");

    }

    @Test
    void usesDefaultWhenVariableMissing() throws IOException {
        when(varProvider.get("CFG_DATABASE_HOST_FILE")).thenReturn(null);
        when(varProvider.get("CFG_DATABASE_HOST")).thenReturn(null);

        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");
        final Result<String> result = interpolator.interpolate("host: ${CFG_DATABASE_HOST:-mariadb}");

        assertThat(result.getContent()).isEqualTo("host: mariadb");
        assertThat(result.getReplacementCount()).isEqualTo(1);
        assertThat(result.getMissingVariables()).isEmpty();
    }

    @Test
    void environmentValueOverridesDefault() throws IOException {
        when(varProvider.get("CFG_DATABASE_HOST_FILE")).thenReturn(null);
        when(varProvider.get("CFG_DATABASE_HOST")).thenReturn("mysql");

        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");
        final Result<String> result = interpolator.interpolate("host: ${CFG_DATABASE_HOST:-mariadb}");

        assertThat(result.getContent()).isEqualTo("host: mysql");
        assertThat(result.getReplacementCount()).isEqualTo(1);
        assertThat(result.getMissingVariables()).isEmpty();
    }

    @Test
    void usesDefaultWhenVariableIsEmpty() throws IOException {
        when(varProvider.get("CFG_DATABASE_HOST_FILE")).thenReturn(null);
        when(varProvider.get("CFG_DATABASE_HOST")).thenReturn("");

        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");
        final Result<String> result = interpolator.interpolate("host: ${CFG_DATABASE_HOST:-mariadb}");

        assertThat(result.getContent()).isEqualTo("host: mariadb");
        assertThat(result.getReplacementCount()).isEqualTo(1);
        assertThat(result.getMissingVariables()).isEmpty();
    }

    @Test
    void fileValueOverridesDefault(@TempDir Path tempDir) throws IOException {
        final Path valueFile = tempDir.resolve("secret.txt");
        Files.writeString(valueFile, "from-file\n");
        when(varProvider.get("CFG_SECRET_FILE")).thenReturn(valueFile.toString());

        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");
        final Result<String> result = interpolator.interpolate("value: ${CFG_SECRET:-fallback}");

        assertThat(result.getContent()).isEqualTo("value: from-file");
        assertThat(result.getReplacementCount()).isEqualTo(1);
        assertThat(result.getMissingVariables()).isEmpty();
    }

    @Test
    void leavesUnprefixedDefaultPlaceholderUntouched() throws IOException {
        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");
        final Result<String> result = interpolator.interpolate("value: ${IGNORE_THIS:-fallback}");

        assertThat(result.getContent()).isEqualTo("value: ${IGNORE_THIS:-fallback}");
        assertThat(result.getReplacementCount()).isZero();
        assertThat(result.getMissingVariables()).isEmpty();
    }

    @Test
    void failsWhenValueFileCannotBeRead(@TempDir Path tempDir) {
        // A directory is the typical case: container engines create a missing bind-mount source
        // as a directory, so the *_FILE path exists but cannot be read as a value.
        when(varProvider.get("CFG_SECRET_FILE"))
            .thenReturn(tempDir.toString());

        final Interpolator interpolator = new Interpolator(varProvider, "CFG_");

        assertThatThrownBy(() -> interpolator.interpolate("${CFG_SECRET}"))
            .isInstanceOf(InvalidParameterException.class)
            .hasMessageContaining(tempDir.toString())
            .hasCauseInstanceOf(IOException.class);
    }
}