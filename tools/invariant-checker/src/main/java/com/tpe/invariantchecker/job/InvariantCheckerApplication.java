package com.tpe.invariantchecker.job;

import com.tpe.invariantchecker.ProductionChecks;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.client.RestClient;

/**
 * The production invariant checks (specs/26-observability.md §12): the checks of {@link ProductionChecks} on their
 * schedule, results on {@code /actuator/prometheus}.
 */
@SpringBootApplication
@EnableConfigurationProperties(InvariantCheckerProperties.class)
public class InvariantCheckerApplication {

    public static void main(String[] args) {
        SpringApplication.run(InvariantCheckerApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean(destroyMethod = "close")
    StandbyDatabases standbyDatabases(InvariantCheckerProperties properties, Environment environment) {
        return new StandbyDatabases(properties, environment.acceptsProfiles(Profiles.of("local")));
    }

    @Bean
    ThreadPoolTaskScheduler invariantCheckScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(ProductionChecks.ALL.size());
        scheduler.setThreadNamePrefix("invariant-check-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }

    @Bean
    CheckSchedule checkSchedule(ThreadPoolTaskScheduler invariantCheckScheduler, StandbyDatabases databases,
            InvariantCheckerProperties properties, MeterRegistry registry, Clock clock) {
        List<CheckRunner> runners = ProductionChecks.ALL.stream()
                .map(check -> new CheckRunner(check, databases, properties.settings(), clock, registry)).toList();
        return new CheckSchedule(invariantCheckScheduler, clock, runners);
    }

    @Bean
    AdminApiClient adminApiClient(RestClient.Builder builder, InvariantCheckerProperties properties,
            ObjectProvider<AdminApiClient.AccessToken> token) {
        return new AdminApiClient(builder, properties.admin(),
                token.getIfAvailable(() -> AdminApiClient.AccessToken.NONE));
    }
}
