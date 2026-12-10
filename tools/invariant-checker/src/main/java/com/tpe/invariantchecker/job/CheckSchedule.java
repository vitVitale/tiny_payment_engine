package com.tpe.invariantchecker.job;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.TaskScheduler;

/**
 * Every check at its interval of specs/25-service-levels.md §6, the first run at start. Each check has its own
 * thread, so a slow hourly check delays no other; a run that overruns its interval delays only its own next run.
 */
final class CheckSchedule implements SmartLifecycle {

    private final TaskScheduler scheduler;
    private final Clock clock;
    private final List<CheckRunner> runners;
    private final List<ScheduledFuture<?>> scheduled = new ArrayList<>();

    CheckSchedule(TaskScheduler scheduler, Clock clock, List<CheckRunner> runners) {
        this.scheduler = scheduler;
        this.clock = clock;
        this.runners = List.copyOf(runners);
    }

    @Override
    public synchronized void start() {
        var now = clock.instant();
        runners.forEach(runner -> scheduled.add(scheduler.scheduleAtFixedRate(runner::run, now, runner.interval())));
    }

    @Override
    public synchronized void stop() {
        scheduled.forEach(future -> future.cancel(false));
        scheduled.clear();
    }

    @Override
    public synchronized boolean isRunning() {
        return !scheduled.isEmpty();
    }
}
