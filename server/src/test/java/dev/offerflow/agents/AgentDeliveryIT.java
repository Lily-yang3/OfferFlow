package dev.offerflow.agents;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.UsageModels;
import dev.offerflow.agents.AgentModels.*;
import static org.assertj.core.api.Assertions.*;

/** Real RabbitMQ and independent production WorkerProcess JVMs; only source-verification checkpoints are fixtures. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=false"})
@ActiveProfiles("integration")
class AgentDeliveryIT extends AgentIntegrationSupport {
	private final List<Worker> workers = new ArrayList<>();
	private RabbitSettings rabbit;
	private int workerNumber;
	private record Worker(Process process, Path log) {}

	@BeforeEach void routes() {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).matches("offerflow_(?:upgrade_)?agent_live_[a-f0-9]{12}");
		var name = "offerflow.agent.it." + UUID.randomUUID();
		rabbit = new RabbitSettings("127.0.0.1", Integer.parseInt(System.getenv("OFFERFLOW_RABBIT_PORT")),
			System.getenv("OFFERFLOW_RABBIT_USERNAME"), System.getenv("OFFERFLOW_RABBIT_PASSWORD"),
			System.getenv("OFFERFLOW_RABBIT_VIRTUALHOST"), name, name, "agent");
		assertThat(rabbit.port()).isEqualTo(56777);
	}

	@AfterEach void stopOwnedWorkersAndRoutes() throws Exception {
		for (var worker : List.copyOf(workers)) stop(worker, false);
		if (rabbit != null) {
			try (var connection = broker(); var channel = connection.createChannel()) {
				channel.queueDelete(rabbit.queue()); channel.queueDelete(rabbit.queue() + ".rejected");
				channel.exchangeDelete(rabbit.exchange()); channel.exchangeDelete(rabbit.exchange() + ".rejected");
			}
		}
	}

	@Test void productionRuntimePublishesValidatedReviewAndRedeliveryDoesNotRepeatCalls() throws Exception {
		var queued = submit(sample(alice), Scenario.REPAIR_ONCE);
		var worker = start();
		var done = waitRun(queued.id(), State.COMPLETED, Duration.ofSeconds(30));
		assertThat(done.usage().calls()).isEqualTo(8);
		assertThat(done.report().simulated()).isTrue();
		var message = jobMapper.envelope(done.job().dispatches().getFirst().id());
		var publisher = new RabbitPublisher(rabbit, json);
		assertThat(publisher.publish(message)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> content(worker.log()).contains("\"claim\":\"DUPLICATE\""), Duration.ofSeconds(15));
		assertThat(agents.get(alice.id, queued.id()).report()).isEqualTo(done.report());
		assertThat(agents.get(alice.id, queued.id()).usage()).isEqualTo(done.usage());
		noFormalWrites();
		record("production-complete-redelivery", Map.of("run", done, "entry_point", "OfferFlowApplication --worker",
			"mock_adapter", AgentRules.VERSION, "real_asr_ocr", false, "rabbit_queue", rabbit.queue()));
	}

	@Test void productionCancellationCannotPublishItsRealLateMockResponse() throws Exception {
		var queued = submit(sample(alice), Scenario.SLOW_SUCCESS);
		start();
		until(() -> agents.get(alice.id, queued.id()).usage().reservedMicros() == 1_000_000, Duration.ofSeconds(20));
		var active = agents.get(alice.id, queued.id());
		var cancelled = parsed(alice.write("/api/analyses/" + queued.id() + "/cancel", new VersionInput(active.version()), null), 200);
		assertThat(cancelled.state()).isEqualTo(State.CANCELLED);
		until(() -> recovery.slots(alice.id).slots().isEmpty(), Duration.ofSeconds(15));
		var done = agents.get(alice.id, queued.id());
		assertThat(done.state()).isEqualTo(State.CANCELLED);
		assertThat(done.report()).isNull();
		assertThat(done.usage().settledMicros()).isEqualTo(1_000_000);
		assertThat(done.usage().unknownMicros()).isZero();
		assertThat(jobMapper.steps(alice.id, queued.job().id()).getFirst().resultJson()).isNull();
		noFormalWrites();
		record("production-cancel-late-mock-response", done);
	}

	@Test void fullSlotsRecoverFromProvenProcessExitAndRestartReusesCheckpointsWithoutResettingUnknownFees() throws Exception {
		var sample = sample(alice);
		var first = submit(sample, Scenario.SLOW_SUCCESS);
		var second = submit(sample, Scenario.SLOW_SUCCESS);
		var third = submit(sample, Scenario.SUCCESS);
		var a = start();
		var b = start();
		until(() -> recovery.slots(alice.id).slots().size() == 2, Duration.ofSeconds(25));
		var c = start();
		until(() -> agents.get(alice.id, third.id()).problem() == Problem.CONCURRENCY_LIMIT, Duration.ofSeconds(20));
		assertThat(agents.get(alice.id, third.id()).usage().calls()).isZero();
		until(() -> completedContext(first.id()) && completedContext(second.id())
			&& hasStartedModel(first.id()) && hasStartedModel(second.id()), Duration.ofSeconds(25));
		var beforeFirst = agents.get(alice.id, first.id());
		var beforeSecond = agents.get(alice.id, second.id());
		var oldSlots = recovery.slots(alice.id).slots();
		assertThat(oldSlots).hasSize(2);
		stop(a, true);
		stop(b, true);
		stop(c, false);
		assertThat(usageMapper.heldSlots(alice.id)).isEqualTo(2);
		for (var slot : oldSlots) expire(slot.jobId());
		var full = recovery.slots(alice.id);
		assertThat(full.slots()).allSatisfy(slot -> assertThat(slot.state()).isEqualTo("UNKNOWN"));
		var usageBefore = Map.of(first.id(), agents.get(alice.id, first.id()).usage(), second.id(), agents.get(alice.id, second.id()).usage());
		var recoveries = new ArrayList<UsageModels.Recovery>();
		for (var slot : full.slots()) {
			var path = "/api/usage/slots/" + slot.stepId() + "/" + slot.generation() + "/recover";
			status(bob.write(path, new UsageModels.Recover(slot.jobVersion(), slot.workerId()), UUID.randomUUID()), 404);
			status(alice.write(path, new UsageModels.Recover(slot.jobVersion(), UUID.randomUUID()), UUID.randomUUID()), 409);
			status(alice.write(path, new UsageModels.Recover(slot.jobVersion() + 1, slot.workerId()), UUID.randomUUID()), 409);
			var key = UUID.randomUUID();
			var request = new UsageModels.Recover(slot.jobVersion(), slot.workerId());
			var response = alice.write(path, request, key);
			status(response, 200);
			var audit = json.readValue(response.body(), UsageModels.Recovery.class);
			assertThat(audit.basis()).isEqualTo("LOCAL_OS_LOCK_AND_PROCESS_EXIT");
			var replay = alice.write(path, request, key);
			status(replay, 200);
			assertThat(json.readValue(replay.body(), UsageModels.Recovery.class)).isEqualTo(audit);
			recoveries.add(audit);
		}
		assertThat(usageMapper.heldSlots(alice.id)).isZero();
		assertThat(agents.get(alice.id, first.id()).usage()).isEqualTo(usageBefore.get(first.id()));
		assertThat(agents.get(alice.id, second.id()).usage()).isEqualTo(usageBefore.get(second.id()));
		assertThat(usageBefore.values()).allSatisfy(summary -> assertThat(summary.unknownMicros()).isGreaterThanOrEqualTo(1_000_000));
		due(first.job().id()); due(second.job().id());
		var restartedA = start();
		var restartedB = start();
		until(() -> usageMapper.heldSlots(alice.id) == 2, Duration.ofSeconds(20));
		for (var slot : oldSlots) {
			var envelope = jobMapper.outbox(alice.id, slot.jobId()).stream().filter(event -> event.attempt() == 1).findFirst().orElseThrow();
			usage.release(new JobModels.Lease(jobMapper.envelope(envelope.id()), slot.workerId(), slot.generation(), AgentService.STEP, "{}", List.of()));
		}
		assertThat(usageMapper.heldSlots(alice.id)).isEqualTo(2);
		var doneFirst = waitRun(first.id(), State.COMPLETED, Duration.ofSeconds(65));
		var doneSecond = waitRun(second.id(), State.COMPLETED, Duration.ofSeconds(65));
		for (var done : List.of(doneFirst, doneSecond)) {
			assertThat(done.usage().calls()).isEqualTo(8);
			assertThat(done.usage().unknownMicros()).isEqualTo(1_000_000);
			assertThat(done.usage().settledMicros()).isEqualTo(7_000_000);
			assertThat(done.actions()).filteredOn(action -> action.kind() == Kind.TOOL && action.name().equals("get_case_context")).hasSize(1);
			assertThat(done.activity().unknownMillis()).isEqualTo(30_000);
			assertThat(done.report()).isNotNull();
		}
		assertThat(count("usage_slot_recoveries", alice.id)).isEqualTo(2);
		noFormalWrites();
		record("production-full-slot-recovery", Map.of("before", List.of(beforeFirst, beforeSecond), "occupied_full", full,
			"recovery_audits", recoveries, "after", List.of(doneFirst, doneSecond),
			"lease_expiry_fixture", "Only these owned jobs were advanced to an expired lease; process termination was real SIGKILL.",
			"restarted_logs", List.of(restartedA.log().getFileName().toString(), restartedB.log().getFileName().toString())));
	}

	private boolean completedContext(UUID id) {
		return mapper.actions(alice.id, id).stream().anyMatch(action -> action.kind() == Kind.TOOL
			&& action.name().equals("get_case_context") && action.state() == ActionState.COMPLETED);
	}
	private boolean hasStartedModel(UUID id) {
		return mapper.actions(alice.id, id).stream().anyMatch(action -> action.kind() == Kind.MODEL && action.state() == ActionState.STARTED);
	}
	private View waitRun(UUID id, State state, Duration timeout) throws Exception {
		until(() -> {
			var view = agents.get(alice.id, id);
			assertThat(view.state()).withFailMessage("Run stopped: %s/%s", view.state(), view.problem()).isNotEqualTo(State.FAILED);
			return view.state() == state;
		}, timeout);
		return agents.get(alice.id, id);
	}
	private Worker start() throws Exception {
		var path = Path.of(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")).resolve("worker-" + UUID.randomUUID() + "-" + (++workerNumber) + ".log");
		var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
			"-Xmx256m", "-cp", System.getProperty("surefire.test.class.path"), "dev.offerflow.OfferFlowApplication",
			"--worker", "--spring.profiles.active=integration", "--offerflow.rabbit.exchange=" + rabbit.exchange(),
			"--offerflow.rabbit.queue=" + rabbit.queue(), "--offerflow.rabbit.routing-key=" + rabbit.routingKey(),
			"--offerflow.agents.demo-enabled=true", "--offerflow.parsing.demo-enabled=true",
			"--offerflow.assets.enabled=false", "--offerflow.reminders.scheduling-enabled=false");
		var worker = new Worker(command.redirectErrorStream(true).redirectOutput(path.toFile()).start(), path);
		workers.add(worker);
		until(() -> {
			assertThat(worker.process().isAlive()).withFailMessage("Worker exited; read %s", path).isTrue();
			return content(path).contains("\"event\":\"job_runtime_ready\"");
		}, Duration.ofSeconds(35));
		return worker;
	}
	private void stop(Worker worker, boolean kill) throws Exception {
		if (!workers.contains(worker)) return;
		if (kill) worker.process().destroyForcibly(); else worker.process().destroy();
		var graceful = worker.process().waitFor(12, TimeUnit.SECONDS);
		if (!graceful) { worker.process().destroyForcibly(); assertThat(worker.process().waitFor(10, TimeUnit.SECONDS)).isTrue(); }
		workers.remove(worker);
		Files.writeString(Path.of(worker.log() + ".exit.json"), json.writeValueAsString(Map.of(
			"pid", worker.process().pid(), "injected_sigkill", kill, "forced_cleanup_fallback", !graceful,
			"exit_code", worker.process().exitValue(), "production_entrypoint", "OfferFlowApplication --worker")));
		assertThat(graceful).as("Only explicitly injected kills may use forcible process termination").isTrue();
	}
	private com.rabbitmq.client.Connection broker() throws Exception {
		var factory = new com.rabbitmq.client.ConnectionFactory();
		factory.setHost(rabbit.host()); factory.setPort(rabbit.port()); factory.setUsername(rabbit.username());
		factory.setPassword(rabbit.password()); factory.setVirtualHost(rabbit.virtualHost()); factory.setAutomaticRecoveryEnabled(false);
		return factory.newConnection("offerflow-agent-owned-tests");
	}
	private static String content(Path file) {
		try { return Files.readString(file); }
		catch (IOException failure) { throw new IllegalStateException(failure); }
	}
	private static void until(BooleanSupplier condition, Duration timeout) throws Exception {
		var end = System.nanoTime() + timeout.toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() >= end) throw new AssertionError("Timed out waiting for the owned production Worker state");
			Thread.sleep(60);
		}
	}
}
