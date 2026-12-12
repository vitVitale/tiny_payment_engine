package com.tpe.slorules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Golden files of specs/26-observability.md §8.2: one SLO file per SLI shape and the rules it generates. The expected
 * files were written by hand from 25 §9.1 and 26 §8.2, not produced by the generator.
 */
class SloRulesTest {

    @Test
    void anEventSliGeneratesRatesRatiosBudgetAndTheThreeBurnAlertsWithTheEventMinimum() {
        assertThat(SloRules.generate(resource("events.slo.yml"))).isEqualTo(resource("events.rules.yml"));
    }

    @Test
    void aLatencySliCountsEventsAboveTheThresholdBucketAndATier1ServicePagesOnlyOnTheFastBurn() {
        assertThat(SloRules.generate(resource("latency.slo.yml"))).isEqualTo(resource("latency.rules.yml"));
    }

    @Test
    void aTimesliceSliRecordsOneEventPerMinuteBadWhenItsConditionHoldsWithoutAnEventMinimum() {
        assertThat(SloRules.generate(resource("timeslice.slo.yml"))).isEqualTo(resource("timeslice.rules.yml"));
    }

    @Test
    void anUnknownFieldFailsGeneration() {
        String sloFile = resource("events.slo.yml").replace("    objective: 0.9999\n", "    objective: 0.9999\n    window: 28d\n");

        assertThatThrownBy(() -> SloRules.generate(sloFile))
                .isInstanceOf(SloFileException.class)
                .hasMessageContaining("an SLO has unknown fields [window]");
    }

    @Test
    void anUnknownSliShapeFieldFailsGeneration() {
        String sloFile = resource("events.slo.yml").replace("bad: outcome", "bads: outcome");

        assertThatThrownBy(() -> SloRules.generate(sloFile))
                .isInstanceOf(SloFileException.class)
                .hasMessageContaining("SLO-ORC-01.sli.events has unknown fields [bads]");
    }

    @Test
    void aMissingObjectiveFailsGeneration() {
        String sloFile = resource("events.slo.yml").replace("    objective: 0.9999\n", "");

        assertThatThrownBy(() -> SloRules.generate(sloFile))
                .isInstanceOf(SloFileException.class)
                .hasMessageContaining("SLO-ORC-01 is missing objective");
    }

    @Test
    void aLatencyThresholdThatIsNotABucketFailsGeneration() {
        String sloFile = resource("latency.slo.yml").replace("threshold: 1", "threshold: 0.75");

        assertThatThrownBy(() -> SloRules.generate(sloFile))
                .isInstanceOf(SloFileException.class)
                .hasMessageContaining("SLO-SMP-03: threshold 0.75 s is not a bucket of tpe.payment.stage.duration");
    }

    @Test
    void aSelectorWithoutMatchersInBracesFailsGeneration() {
        String sloFile = resource("latency.slo.yml")
                .replace("tpe_payment_stage_duration_seconds{application=\"sample-service\",stage=\"ACCEPTED_TO_SEND\"}",
                        "tpe_payment_stage_duration_seconds");

        assertThatThrownBy(() -> SloRules.generate(sloFile))
                .isInstanceOf(SloFileException.class)
                .hasMessageContaining("SLO-SMP-03.sli.latency: histogram must be metric{matchers}");
    }

    static String resource(String name) {
        try (InputStream in = SloRulesTest.class.getResourceAsStream("/golden/" + name)) {
            if (in == null) {
                throw new IllegalArgumentException("no test resource golden/" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
