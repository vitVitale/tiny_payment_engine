package com.tpe.slorules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The drift check of specs/26-observability.md §8.1: the build regenerates the rules of every {@code deploy/slo} file
 * and fails when the committed output differs, leaving the regenerated files in the working tree to be committed.
 */
class GeneratedRulesTest {

    static final Path REPOSITORY = Path.of("../..");

    @Test
    void theCommittedRulesMatchTheSloFiles() throws IOException {
        var changed = GeneratedRules.sync(
                REPOSITORY.resolve("deploy/slo"), REPOSITORY.resolve("deploy/observability/rules/generated"));

        assertThat(changed)
                .as("deploy/observability/rules/generated is out of date; it has been regenerated, commit it")
                .isEmpty();
    }

    @Test
    void syncWritesMissingRulesRewritesChangedOnesAndRemovesThoseWithoutAnSloFile(@TempDir Path dir)
            throws IOException {
        Path slo = Files.createDirectories(dir.resolve("slo"));
        Path out = Files.createDirectories(dir.resolve("generated"));
        Files.writeString(slo.resolve("payment-orchestrator.yml"), SloRulesTest.resource("events.slo.yml"));
        Files.writeString(out.resolve("old-service.rules.yml"), "groups: []\n");

        assertThat(GeneratedRules.sync(slo, out))
                .containsExactly("old-service.rules.yml", "payment-orchestrator.rules.yml");
        assertThat(Files.readString(out.resolve("payment-orchestrator.rules.yml"), StandardCharsets.UTF_8))
                .isEqualTo(SloRulesTest.resource("events.rules.yml"));
        assertThat(out.resolve("old-service.rules.yml")).doesNotExist();
        assertThat(GeneratedRules.sync(slo, out)).isEmpty();

        Files.writeString(out.resolve("payment-orchestrator.rules.yml"), "edited by hand\n");
        assertThat(GeneratedRules.sync(slo, out)).containsExactly("payment-orchestrator.rules.yml");
    }

    @Test
    void anSloFileMustBeNamedAfterItsService(@TempDir Path dir) throws IOException {
        Path slo = Files.createDirectories(dir.resolve("slo"));
        Files.writeString(slo.resolve("orchestrator.yml"), SloRulesTest.resource("events.slo.yml"));

        assertThatThrownBy(() -> GeneratedRules.sync(slo, dir.resolve("generated")))
                .isInstanceOf(SloFileException.class)
                .hasMessageContaining("orchestrator.yml declares service payment-orchestrator");
    }
}
