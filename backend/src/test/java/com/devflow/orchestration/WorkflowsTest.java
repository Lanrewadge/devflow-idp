package com.devflow.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.devflow.deployments.DeploymentEvent;
import com.devflow.provisioning.WorkerEvent;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Workflow logic against Temporal's time-skipping test server, with activities that only record their calls. */
class WorkflowsTest {

    static final Timeouts TIMEOUTS = new Timeouts(1800, 3600, 72 * 3600, 1800, 900);

    final List<String> calls = new CopyOnWriteArrayList<>();
    final UUID restoredDeployment = UUID.randomUUID();
    TestWorkflowEnvironment env;
    WorkflowClient client;

    class Provisioning implements ProvisioningActivities {
        public void dispatch(UUID jobId, String action) { calls.add("dispatch " + action); }
        public void planning(UUID jobId) { calls.add("planning"); }
        public void attemptFailed(UUID jobId, int attempt, String error) { calls.add("attemptFailed " + attempt); }
        public void planned(UUID jobId, String summary, List<Map<String, Object>> changes, boolean awaitingApproval) { calls.add("planned " + awaitingApproval); }
        public void reviewed(UUID jobId, ProvisionWorkflow.Review review, boolean reconcile) { calls.add("reviewed " + review.approve()); }
        public void expired(UUID jobId, boolean reconcile) { calls.add("expired " + reconcile); }
        public void applied(UUID jobId, List<WorkerEvent.Resource> resources, Map<String, Object> outputs, boolean reconcile) { calls.add("applied " + reconcile); }
        public void failed(UUID jobId, int attempt, String error, boolean reconcile) { calls.add("failed " + error); }
    }

    class Deployments implements DeploymentActivities {
        public void dispatch(UUID deploymentId) { calls.add("deploy dispatch " + deploymentId); }
        public void progress(UUID deploymentId, DeploymentEvent event) { calls.add("deploy progress " + event.type()); }
        public void finished(UUID deploymentId, DeploymentEvent event, boolean reconcile) { calls.add("deploy finished " + event.type() + " " + reconcile); }
        public void timedOut(UUID deploymentId, String reason, boolean reconcile) { calls.add("deploy timedOut"); }
    }

    class Drift implements DriftActivities {
        public boolean dispatch(UUID checkId) { calls.add("drift dispatch"); return true; }
        public void record(UUID checkId, List<Map<String, Object>> terraform, List<Map<String, Object>> kubernetes, String error) {
            calls.add("drift record " + terraform.size() + "/" + kubernetes.size() + " " + error);
        }
        public int scheduleSweep(String sweepId) { return 0; }
        public UUID restoreDeployment(UUID workflowId) { calls.add("restore"); return restoredDeployment; }
        public void reconciled(UUID workflowId, boolean succeeded, String error) { calls.add("reconciled " + succeeded); }
    }

    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(WorkflowIds.TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(ProvisionWorkflowImpl.class, DeployWorkflowImpl.class, DriftCheckWorkflowImpl.class,
                ReconcileWorkflow.Impl.class);
        worker.registerActivitiesImplementations(new Provisioning(), new Deployments(), new Drift());
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stop() {
        env.close();
    }

    <T> T stub(Class<T> type, String id) {
        return client.newWorkflowStub(type, WorkflowOptions.newBuilder().setTaskQueue(WorkflowIds.TASK_QUEUE).setWorkflowId(id).build());
    }

    static WorkerEvent worker(WorkerEvent.Type type, UUID eventId) {
        return new WorkerEvent(eventId, UUID.randomUUID(), type, 1, type == WorkerEvent.Type.FAILED ? "boom" : null, "1 to add",
                List.of(), List.of(), Map.of(), List.of());
    }

    static WorkerEvent worker(WorkerEvent.Type type) {
        return worker(type, UUID.randomUUID());
    }

    static DeploymentEvent deployment(DeploymentEvent.Type type) {
        return new DeploymentEvent(UUID.randomUUID(), UUID.randomUUID(), type, 1, null, null, null, null, List.of(), null);
    }

    void awaitCall(String call) throws InterruptedException {
        for (int i = 0; i < 200 && !calls.contains(call); i++) {
            Thread.sleep(25);
        }
        assertThat(calls).contains(call);
    }

    @Test
    void anUnreviewedPlanExpiresAndCancels() throws Exception {
        ProvisionWorkflow wf = stub(ProvisionWorkflow.class, "provision-expiry");
        UUID requester = UUID.randomUUID();
        WorkflowClient.start(wf::run, new ProvisionWorkflow.Input(UUID.randomUUID(), UUID.randomUUID(), requester, true, false, TIMEOUTS));
        wf.workerEvent(worker(WorkerEvent.Type.PLANNED));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("CANCELLED");
        assertThat(calls).containsExactly("dispatch PLAN", "planned true", "expired false");
    }

    @Test
    void theRequesterCannotApproveAndAnotherMaintainerCan() throws Exception {
        ProvisionWorkflow wf = stub(ProvisionWorkflow.class, "provision-review");
        UUID requester = UUID.randomUUID();
        WorkflowClient.start(wf::run, new ProvisionWorkflow.Input(UUID.randomUUID(), UUID.randomUUID(), requester, true, false, TIMEOUTS));
        UUID planned = UUID.randomUUID();
        wf.workerEvent(worker(WorkerEvent.Type.PLANNED, planned));
        wf.workerEvent(worker(WorkerEvent.Type.PLANNED, planned));
        awaitCall("planned true");

        assertThatThrownBy(() -> wf.review(new ProvisionWorkflow.Review(requester, true, "mine"))).isInstanceOf(WorkflowUpdateException.class)
                .rootCause().hasMessageContaining("Four-eyes");
        assertThat(wf.review(new ProvisionWorkflow.Review(UUID.randomUUID(), true, "looks right"))).isEqualTo("APPLYING");
        assertThatThrownBy(() -> wf.review(new ProvisionWorkflow.Review(UUID.randomUUID(), false, "too late"))).isInstanceOf(WorkflowUpdateException.class)
                .rootCause().hasMessageContaining("not awaiting approval");

        awaitCall("dispatch APPLY");
        wf.workerEvent(worker(WorkerEvent.Type.APPLIED));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("SUCCEEDED");
        assertThat(wf.eventsReceived()).as("the repeated PLANNED was dropped").isEqualTo(2);
        assertThat(calls).containsExactly("dispatch PLAN", "planned true", "reviewed true", "dispatch APPLY", "applied false");
    }

    @Test
    void aMissingPlanFailsTheJobAfterTheDeadline() {
        ProvisionWorkflow wf = stub(ProvisionWorkflow.class, "provision-timeout");
        WorkflowClient.start(wf::run, new ProvisionWorkflow.Input(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), false, false, TIMEOUTS));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("FAILED");
        assertThat(calls).containsExactly("dispatch PLAN", "failed No plan was reported within 30m");
    }

    @Test
    void aSilentDeploymentWorkerTimesOut() {
        DeployWorkflow wf = stub(DeployWorkflow.class, "deploy-timeout");
        UUID deploymentId = UUID.randomUUID();
        WorkflowClient.start(wf::run, new DeployWorkflow.Input(UUID.randomUUID(), deploymentId, false, TIMEOUTS));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("FAILED");
        assertThat(calls).containsExactly("deploy dispatch " + deploymentId, "deploy timedOut");
    }

    @Test
    void aDriftCheckWaitsForTerraformAndTheCluster() throws Exception {
        DriftCheckWorkflow wf = stub(DriftCheckWorkflow.class, "drift-check");
        WorkflowClient.start(wf::run, new DriftCheckWorkflow.Input(UUID.randomUUID(), UUID.randomUUID(), TIMEOUTS));
        awaitCall("drift dispatch");
        wf.workerEvent(new WorkerEvent(UUID.randomUUID(), UUID.randomUUID(), WorkerEvent.Type.DRIFT_CHECKED, 1, null, null, null, null, null,
                List.of(Map.of("address", "module.environment.aws_security_group.app"))));
        wf.deploymentEvent(new DeploymentEvent(UUID.randomUUID(), null, DeploymentEvent.Type.DRIFT_CHECKED, 1, null, null, null, null,
                List.of(), UUID.randomUUID()));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("DRIFTED");
        assertThat(calls).containsExactly("drift dispatch", "drift record 1/0 null");
    }

    @Test
    void aDriftCheckWithoutAnswersFails() {
        DriftCheckWorkflow wf = stub(DriftCheckWorkflow.class, "drift-silent");
        WorkflowClient.start(wf::run, new DriftCheckWorkflow.Input(UUID.randomUUID(), UUID.randomUUID(), TIMEOUTS));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("FAILED");
        assertThat(calls).containsExactly("drift dispatch", "drift record 0/0 No drift result within 15m");
    }

    @Test
    void aReconcileAppliesAfterApprovalThenRestoresTheLastRelease() throws Exception {
        UUID workflowId = UUID.randomUUID();
        ReconcileWorkflow wf = stub(ReconcileWorkflow.class, WorkflowIds.reconcile(workflowId));
        WorkflowClient.start(wf::run, new ReconcileWorkflow.Input(workflowId, UUID.randomUUID(), UUID.randomUUID(), TIMEOUTS));
        ProvisionWorkflow provision = client.newWorkflowStub(ProvisionWorkflow.class, WorkflowIds.provision(workflowId));
        awaitCall("dispatch PLAN");
        provision.workerEvent(worker(WorkerEvent.Type.PLANNED));
        awaitCall("planned true");
        provision.review(new ProvisionWorkflow.Review(UUID.randomUUID(), true, "restore it"));
        awaitCall("dispatch APPLY");
        provision.workerEvent(worker(WorkerEvent.Type.APPLIED));

        awaitCall("deploy dispatch " + restoredDeployment);
        DeployWorkflow deploy = client.newWorkflowStub(DeployWorkflow.class, WorkflowIds.deploy(workflowId));
        deploy.deploymentEvent(deployment(DeploymentEvent.Type.SUCCEEDED));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("SUCCEEDED");
        assertThat(calls).containsExactly("dispatch PLAN", "planned true", "reviewed true", "dispatch APPLY", "applied true", "restore",
                "deploy dispatch " + restoredDeployment, "deploy finished SUCCEEDED true", "reconciled true");
    }

    @Test
    void aRejectedReconcileLeavesTheEnvironmentDrifted() {
        UUID workflowId = UUID.randomUUID();
        ReconcileWorkflow wf = stub(ReconcileWorkflow.class, WorkflowIds.reconcile(workflowId));
        WorkflowClient.start(wf::run, new ReconcileWorkflow.Input(workflowId, UUID.randomUUID(), UUID.randomUUID(),
                new Timeouts(1800, 3600, 60, 1800, 900)));
        ProvisionWorkflow provision = client.newWorkflowStub(ProvisionWorkflow.class, WorkflowIds.provision(workflowId));
        env.sleep(Duration.ofSeconds(1));
        provision.workerEvent(worker(WorkerEvent.Type.PLANNED));
        assertThat(WorkflowStub.fromTyped(wf).getResult(String.class)).isEqualTo("CANCELLED");
        assertThat(calls).containsExactly("dispatch PLAN", "planned true", "expired true");
    }
}
