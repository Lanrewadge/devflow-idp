package com.devflow.orchestration;

import com.devflow.common.SafeLog;
import io.temporal.api.enums.v1.ScheduleOverlapPolicy;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.schedules.Schedule;
import io.temporal.client.schedules.ScheduleActionStartWorkflow;
import io.temporal.client.schedules.ScheduleAlreadyRunningException;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleIntervalSpec;
import io.temporal.client.schedules.ScheduleOptions;
import io.temporal.client.schedules.SchedulePolicy;
import io.temporal.client.schedules.ScheduleSpec;
import io.temporal.client.schedules.ScheduleUpdate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Keeps the Temporal Schedule that runs the drift sweep in line with devflow.temporal.drift.interval; retried until Temporal answers. */
@Component
@ConditionalOnProperty(name = "devflow.temporal.drift.schedule-enabled", havingValue = "true")
public class DriftSchedule implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DriftSchedule.class);

    private final ScheduleClient schedules;
    private final TemporalProperties properties;
    private volatile boolean running;

    public DriftSchedule(ScheduleClient schedules, TemporalProperties properties) {
        this.schedules = schedules;
        this.properties = properties;
    }

    @Override
    public void start() {
        running = true;
        Thread.ofVirtual().name("drift-schedule").start(this::ensure);
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void ensure() {
        while (running) {
            try {
                apply();
                log.info("Drift sweep scheduled every {}", properties.drift().interval());
                return;
            } catch (RuntimeException e) {
                log.warn("Drift schedule not saved yet, retrying: {}", SafeLog.describe(e));
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void apply() {
        ScheduleSpec spec = ScheduleSpec.newBuilder().setIntervals(List.of(new ScheduleIntervalSpec(properties.drift().interval()))).build();
        Schedule schedule = Schedule.newBuilder()
                .setAction(ScheduleActionStartWorkflow.newBuilder()
                        .setWorkflowType(DriftSweepWorkflow.class)
                        .setOptions(WorkflowOptions.newBuilder().setWorkflowId("drift-sweep").setTaskQueue(WorkflowIds.TASK_QUEUE).build())
                        .build())
                .setSpec(spec)
                .setPolicy(SchedulePolicy.newBuilder().setOverlap(ScheduleOverlapPolicy.SCHEDULE_OVERLAP_POLICY_SKIP).build())
                .build();
        try {
            schedules.createSchedule(WorkflowIds.DRIFT_SCHEDULE, schedule, ScheduleOptions.newBuilder().build());
        } catch (ScheduleAlreadyRunningException e) {
            schedules.getHandle(WorkflowIds.DRIFT_SCHEDULE).update(current ->
                    new ScheduleUpdate(Schedule.newBuilder(current.getDescription().getSchedule()).setSpec(spec).build()));
        }
    }
}
