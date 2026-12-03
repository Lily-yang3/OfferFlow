package dev.offerflow.jobs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.rabbitmq.client.*;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobModels.*;
import dev.offerflow.jobs.OutboxDispatcher.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RabbitBrokerIT {
	private ConfigurableApplicationContext context;
	private JobService jobs;
	private OutboxService outbox;
	private JobMapper mapper;
	private JdbcTemplate db;
	private JsonMapper json;
	private RabbitSettings settings;
	private UUID owner;
	private Connection admin;
	private final List<JobView> created = new ArrayList<>();
	private final List<Child> children = new ArrayList<>();

	@BeforeAll void context() {
		context = BrokerProcessProbe.context(new String[0]);
		jobs = context.getBean(JobService.class); outbox = context.getBean(OutboxService.class);
		mapper = context.getBean(JobMapper.class); db = context.getBean(JdbcTemplate.class);
		json = context.getBean(JsonMapper.class);
	}

	@AfterAll void close() { if (context != null) context.close(); }

	@BeforeEach void isolate() throws Exception {
		var base = context.getBean(RabbitSettings.class);
		var name = "offerflow.it." + UUID.randomUUID().toString().replace("-", "");
		settings = new RabbitSettings(base.host(), base.port(), base.username(), base.password(), base.virtualHost(), name, name, "jobs");
		assertThat(settings.host()).isEqualTo("127.0.0.1");
		owner = UUID.randomUUID();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,'synthetic-only','Broker test','UTC',UTC_TIMESTAMP(6))",
			owner.toString(), "broker-" + owner);
		admin = settings.connectionFactory().newConnection("offerflow-broker-test");
		try (var channel = admin.createChannel()) { RabbitTopology.declare(channel, settings); }
	}

	@AfterEach void cleanup() throws Exception {
		for (var child : children) stop(child);
		children.clear();
		for (var job : created) {
			var current = jobs.get(owner, job.id());
			if (!JobRules.terminal(current.state())) jobs.cancel(owner, current.id(), current.version());
		}
		created.clear();
		if (admin != null) admin.abort(1000);
		try (var connection = settings.connectionFactory().newConnection("offerflow-broker-test-cleanup");
				var channel = connection.createChannel()) {
			channel.queueDelete(settings.queue());
			channel.queueDelete(settings.rejectedQueue());
			channel.exchangeDelete(settings.exchange());
			channel.exchangeDelete(settings.rejectedExchange());
		}
	}

	@Test @Order(1)
	void realMandatoryReturnOverridesAckAndTheSamePersistedEventCanThenRoute() throws Exception {
		var job = submit(2, "probe");
		var event = event(job);
		try (var channel = admin.createChannel()) { channel.queueUnbind(settings.queue(), settings.exchange(), settings.routingKey()); }
		assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.RETRY_OR_EXHAUSTED);
		var returned = jobs.get(owner, job.id()).dispatches().getFirst();
		assertThat(returned.lastError()).isEqualTo(PublishFailure.UNROUTABLE);
		assertThat(returned.state()).isEqualTo(PublishState.PENDING);
		try (var channel = admin.createChannel()) {
			assertThat(channel.basicGet(settings.queue(), true)).isNull();
			channel.queueBind(settings.queue(), settings.exchange(), settings.routingKey());
		}
		ready(event);
		assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.CONFIRMED);
		try (var channel = admin.createChannel()) {
			var message = get(channel, settings.queue());
			assertThat(json.readValue(message.getBody(), JobModels.Envelope.class)).isEqualTo(event);
			assertThat(message.getProps().getDeliveryMode()).isEqualTo(2);
			assertThat(message.getProps().getMessageId()).isEqualTo(event.eventId().toString());
			channel.basicAck(message.getEnvelope().getDeliveryTag(), false);
		}
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.QUEUED);
		assertThat(step(job).attempt()).isZero();
	}

	@Test @Order(2)
	void aRealQueueOverflowNackIsNotRecordedAsSuccessfulPublication() throws Exception {
		try (var channel = admin.createChannel()) {
			channel.queueDelete(settings.queue());
			channel.queueDeclare(settings.queue(), true, false, false,
				Map.of("x-queue-type", "classic", "x-max-length", 1, "x-overflow", "reject-publish"));
			channel.queueBind(settings.queue(), settings.exchange(), settings.routingKey());
		}
		assertThat(dispatcher().dispatch(event(submit(1, "probe")).eventId())).isEqualTo(Outcome.CONFIRMED);
		var rejected = submit(1, "probe");
		assertThat(dispatcher().dispatch(event(rejected).eventId())).isEqualTo(Outcome.RETRY_OR_EXHAUSTED);
		assertThat(jobs.get(owner, rejected.id()).dispatches().getFirst().lastError()).isEqualTo(PublishFailure.NACKED);
		assertThat(step(rejected).attempt()).isZero();
	}

	@Test @Order(3)
	void aLostConfirmationReplaysTheSameEventAfterRealBrokerAcceptance() throws Exception {
		var job = submit(2, "probe");
		var event = event(job);
		var factory = mock(ConnectionFactory.class);
		var realConnection = settings.connectionFactory().newConnection("offerflow-confirm-loss-injection");
		var realChannel = realConnection.createChannel();
		var wrappedChannel = mock(Channel.class, delegatesTo(realChannel));
		doAnswer(call -> {
			assertThat(realChannel.waitForConfirms((long) call.getArgument(0))).isTrue();
			throw new TimeoutException("Injected loss of an otherwise real broker confirmation before adapter observation");
		}).when(wrappedChannel).waitForConfirms(anyLong());
		var wrappedConnection = mock(Connection.class, delegatesTo(realConnection));
		doReturn(wrappedChannel).when(wrappedConnection).createChannel();
		when(factory.newConnection("offerflow-job-publisher")).thenReturn(wrappedConnection);
		var dispatcher = new OutboxDispatcher(outbox, new RabbitPublisher(factory, settings, json), UUID.randomUUID());
		assertThat(dispatcher.dispatch(event.eventId())).isEqualTo(Outcome.RETRY_OR_EXHAUSTED);
		assertThat(jobs.get(owner, job.id()).dispatches().getFirst().lastError()).isEqualTo(PublishFailure.UNKNOWN);
		ready(event);
		assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.CONFIRMED);
		var executions = new AtomicInteger();
		try (var channel = admin.createChannel()) {
			var consumer = consumer(channel, executions);
			var one = get(channel, settings.queue()); var two = get(channel, settings.queue());
			assertThat(one.getProps().getMessageId()).isEqualTo(two.getProps().getMessageId()).isEqualTo(event.eventId().toString());
			deliver(consumer, one); deliver(consumer, two);
			assertThat(channel.basicGet(settings.queue(), true)).isNull();
		}
		assertThat(executions.get()).isEqualTo(1);
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
		assertThat(step(job).attempt()).isEqualTo(1);
		assertThat(jobs.get(owner, job.id()).dispatches().getFirst().publishAttempts()).isEqualTo(2);
	}

	@Test @Order(4)
	void closingTheConnectionAtAckRedeliversAnAlreadyCommittedResultWithoutExecutingAgain() throws Exception {
		var job = submit(2, "probe");
		assertThat(dispatcher().dispatch(event(job).eventId())).isEqualTo(Outcome.CONFIRMED);
		var firstConnection = settings.connectionFactory().newConnection("offerflow-ack-loss-injection");
		var realChannel = firstConnection.createChannel();
		var message = get(realChannel, settings.queue());
		var failingChannel = mock(Channel.class, delegatesTo(realChannel));
		var savedResult = new AtomicReference<UUID>();
		doAnswer(call -> {
			assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
			savedResult.set(step(job).resultId());
			firstConnection.abort(1000);
			throw new IOException("Injected connection loss before the ack reaches RabbitMQ");
		}).when(failingChannel).basicAck(anyLong(), eq(false));
		var executions = new AtomicInteger();
		var failure = new AtomicReference<Throwable>();
		var worker = new JobWorker(jobs, Map.of("probe", lease -> { executions.incrementAndGet(); return "{}"; }), UUID.randomUUID(), json);
		deliver(new RabbitConsumer(failingChannel, worker, jobs, json, failure::set, () -> {}), message);
		assertThat(failure.get()).isInstanceOf(IOException.class);
		try (var channel = admin.createChannel()) {
			var redelivered = get(channel, settings.queue());
			assertThat(redelivered.getEnvelope().isRedeliver()).isTrue();
			deliver(consumer(channel, executions), redelivered);
		}
		assertThat(executions.get()).isEqualTo(1);
		assertThat(step(job).resultId()).isEqualTo(savedResult.get()).isNotNull();
		assertThat(step(job).attempt()).isEqualTo(1);
	}

	@Test @Order(5)
	void twoRealDeliveriesCannotBothClaimTheSamePersistentStage() throws Exception {
		var job = submit(2, "probe");
		var publisher = new RabbitPublisher(settings, json);
		assertThat(publisher.publish(event(job))).isEqualTo(Confirmation.CONFIRMED);
		assertThat(publisher.publish(event(job))).isEqualTo(Confirmation.CONFIRMED);
		var executions = new AtomicInteger();
		var acquired = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var first = admin.createChannel(); var second = admin.createChannel();
				var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var one = get(first, settings.queue()); var two = get(second, settings.queue());
			var worker = new JobWorker(jobs, Map.of("probe", lease -> {
				executions.incrementAndGet(); acquired.countDown(); await(release); return "{}";
			}), UUID.randomUUID(), json);
			var future = executor.submit(() -> deliver(new RabbitConsumer(first, worker, jobs, json,
				failure -> { throw new AssertionError("Unexpected consumer failure", failure); }, () -> {}), one));
			try {
				assertThat(acquired.await(10, TimeUnit.SECONDS)).isTrue();
				deliver(consumer(second, executions), two);
				assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.RUNNING);
			} finally { release.countDown(); }
			future.get(10, TimeUnit.SECONDS);
		}
		assertThat(executions.get()).isEqualTo(1);
		assertThat(step(job).attempt()).isEqualTo(1);
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
	}

	@Test @Order(6)
	void aForgedEnvelopeIsDeadLetteredWithoutChangingItsReferencedJob() throws Exception {
		var job = submit(2, "probe");
		var event = event(job);
		var forged = new JobModels.Envelope(event.eventId(), event.jobId(), event.stepId(),
			UUID.randomUUID(), event.inputRevision(), event.attempt(), event.requestId());
		assertThat(new RabbitPublisher(settings, json).publish(forged)).isEqualTo(Confirmation.CONFIRMED);
		var before = jobs.get(owner, job.id());
		try (var channel = admin.createChannel()) {
			deliver(consumer(channel, new AtomicInteger()), get(channel, settings.queue()));
			var rejected = get(channel, settings.rejectedQueue());
			assertThat(json.readValue(rejected.getBody(), JobModels.Envelope.class)).isEqualTo(forged);
			channel.basicAck(rejected.getEnvelope().getDeliveryTag(), false);
			assertThat(channel.basicGet(settings.queue(), true)).isNull();
		}
		assertThat(jobs.get(owner, job.id())).isEqualTo(before);
	}

	@Test @Order(7)
	void aLateWorkerCannotOverwriteTheResultOfAReplacementDeliveredThroughRabbitMQ() throws Exception {
		var job = submit(2, "probe");
		var original = event(job);
		assertThat(dispatcher().dispatch(original.eventId())).isEqualTo(Outcome.CONFIRMED);
		var acquired = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var first = admin.createChannel(); var second = admin.createChannel();
				var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var message = get(first, settings.queue());
			var oldWorker = new JobWorker(jobs, Map.of("probe", lease -> {
				acquired.countDown(); await(release); return "{\"stale\":true}";
			}), UUID.randomUUID(), json);
			var future = executor.submit(() -> deliver(new RabbitConsumer(first, oldWorker, jobs, json,
				failure -> { throw new AssertionError("Unexpected old-worker failure", failure); }, () -> {}), message));
			try {
				assertThat(acquired.await(10, TimeUnit.SECONDS)).isTrue();
				expire(job);
				assertThat(jobs.recover(job.id())).isTrue();
				var next = mapper.envelope(jobs.get(owner, job.id()).dispatches().stream().filter(item -> item.attempt() == 2).findFirst().orElseThrow().id());
				until(() -> outbox.due(100).contains(next.eventId()), Duration.ofSeconds(5));
				assertThat(dispatcher().dispatch(next.eventId())).isEqualTo(Outcome.CONFIRMED);
				deliver(consumer(second, new AtomicInteger()), get(second, settings.queue()));
				assertThat(step(job).resultJson()).isEqualTo("{}");
			} finally { release.countDown(); }
			future.get(10, TimeUnit.SECONDS);
		}
		assertThat(step(job).resultJson()).isEqualTo("{}");
		assertThat(step(job).attempt()).isEqualTo(2);
		assertThat(step(job).generation()).isEqualTo(2);
	}

	@Test @Order(8)
	void anEarlyDeliveryReturnsToTheDurableOutboxInsteadOfBeingLostOrBusyRequeued() throws Exception {
		var job = submit(2, "probe");
		var event = event(job);
		assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.CONFIRMED);
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND WHERE id=?", event.stepId().toString());
		var executions = new AtomicInteger();
		try (var channel = admin.createChannel()) {
			deliver(consumer(channel, executions), get(channel, settings.queue()));
			assertThat(channel.basicGet(settings.queue(), true)).isNull();
		}
		assertThat(executions.get()).isZero();
		assertThat(outbox.due(100)).doesNotContain(event.eventId());
		assertThat(jobs.get(owner, job.id()).dispatches().getFirst().state()).isEqualTo(PublishState.PENDING);
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?", event.stepId().toString());
		ready(event);
		assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.CONFIRMED);
		try (var channel = admin.createChannel()) { deliver(consumer(channel, executions), get(channel, settings.queue())); }
		assertThat(executions.get()).isEqualTo(1);
		assertThat(step(job).attempt()).isEqualTo(1);
	}

	@Test @Order(9)
	void realBrokerOutageExhaustionNeedsExplicitRecoveryAndPreservesTheEvent() throws Exception {
		var job = submit(2, "probe");
		var event = event(job);
		var buffered = submit(1, "probe");
		var bufferedEvent = event(buffered);
		assertThat(dispatcher().dispatch(bufferedEvent.eventId())).isEqualTo(Outcome.CONFIRMED);
		var identity = ownedBroker();
		docker("stop", "--time", "20", identity);
		try {
			for (var attempt = 0; attempt < 8; attempt++) {
				ready(event);
				assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.RETRY_OR_EXHAUSTED);
			}
			assertThat(jobs.get(owner, job.id()).dispatches().getFirst().state()).isEqualTo(PublishState.FAILED);
			assertThat(step(job).attempt()).isZero();
		} finally { startBroker(identity); }
		try (var connection = settings.connectionFactory().newConnection("offerflow-persistent-message-check");
				var channel = connection.createChannel()) {
			var survived = get(channel, settings.queue());
			assertThat(survived.getProps().getMessageId()).isEqualTo(bufferedEvent.eventId().toString());
			deliver(consumer(channel, new AtomicInteger()), survived);
		}
		assertThat(jobs.get(owner, buffered.id()).state()).isEqualTo(JobState.COMPLETED);
		assertThat(jobs.get(owner, buffered.id()).dispatches()).singleElement()
			.satisfies(dispatch -> assertThat(dispatch.publishAttempts()).isEqualTo(1));
		assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.NOT_CLAIMED);
		var current = jobs.get(owner, job.id());
		jobs.retryDispatch(owner, current.id(), event.eventId(), current.version());
		assertThat(dispatcher().dispatch(event.eventId())).isEqualTo(Outcome.CONFIRMED);
		try (var connection = settings.connectionFactory().newConnection("offerflow-after-broker-outage");
				var channel = connection.createChannel()) {
			var recovered = get(channel, settings.queue());
			assertThat(recovered.getProps().getMessageId()).isEqualTo(event.eventId().toString());
			deliver(consumer(channel, new AtomicInteger()), recovered);
		}
		var dispatch = jobs.get(owner, job.id()).dispatches().getFirst();
		assertThat(dispatch.publishAttempts()).isEqualTo(9);
		assertThat(dispatch.publishLimit()).isEqualTo(16);
		assertThat(jobs.get(owner, job.id()).state()).isEqualTo(JobState.COMPLETED);
	}

	@Test @Order(10)
	void anIndependentProductionRuntimePersistsItsFiniteRetryBudgetThroughRealConsumption() throws Exception {
		var job = submit(2, "transient-failure");
		var child = start("normal");
		until(() -> jobs.get(owner, job.id()).state() == JobState.FAILED, Duration.ofSeconds(30));
		assertThat(child.process().isAlive()).isTrue();
		assertThat(child.process().pid()).isNotEqualTo(ProcessHandle.current().pid());
		assertThat(step(job).attempt()).isEqualTo(2);
		assertThat(step(job).lastError()).isEqualTo(Failure.TRANSIENT_FAILURE);
		assertThat(step(job).resultId()).isNull();
		assertThat(jobs.get(owner, job.id()).dispatches()).hasSize(2).allSatisfy(dispatch -> assertThat(dispatch.attempt()).isBetween(1, 2));
		Thread.sleep(1500);
		assertThat(step(job).attempt()).isEqualTo(2);
	}

	@Test @Order(11)
	void processDeathAfterClaimRecoversFromDatabaseWithANewLeaseAndFiniteAttempt() throws Exception {
		var job = submit(2, "crash-once");
		var first = start("normal");
		finish(first, 86);
		assertThat(step(job).state()).isEqualTo(StepState.RUNNING);
		assertThat(step(job).attempt()).isEqualTo(1);
		expire(job);
		var second = start("normal");
		until(() -> jobs.get(owner, job.id()).state() == JobState.COMPLETED, Duration.ofSeconds(30));
		assertThat(second.process().pid()).isNotEqualTo(first.process().pid());
		assertThat(step(job).attempt()).isEqualTo(2);
		assertThat(step(job).generation()).isEqualTo(2);
		assertThat(json.readTree(step(job).resultJson()).get("recovered").asBoolean()).isTrue();
	}

	@Test @Order(12)
	void brokerAndWorkerRestartPreserveTheCommittedCheckpointAndResumeOnlyTheUnfinishedStage() throws Exception {
		var job = submit(2, "first", "second");
		var first = start("pause-second");
		until(() -> mapper.steps(owner, job.id()).get(1).state() == StepState.RUNNING, Duration.ofSeconds(30));
		var checkpoint = step(job).resultId();
		assertThat(checkpoint).isNotNull();
		var identity = ownedBroker();
		docker("stop", "--time", "20", identity);
		try {
			finish(first, 1);
			assertThat(step(job).resultId()).isEqualTo(checkpoint);
		} finally { startBroker(identity); }
		db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RUNNING'", job.id().toString());
		var second = start("normal");
		until(() -> jobs.get(owner, job.id()).state() == JobState.COMPLETED, Duration.ofSeconds(30));
		var steps = mapper.steps(owner, job.id());
		assertThat(steps).extracting(Step::attempt).containsExactly(1, 2);
		assertThat(steps.getFirst().resultId()).isEqualTo(checkpoint);
		assertThat(json.readTree(steps.get(1).resultJson()).get("prior_result").asString()).isEqualTo(checkpoint.toString());
		assertThat(second.process().pid()).isNotEqualTo(first.process().pid());
	}

	private JobView submit(int attempts, String... steps) {
		var job = jobs.submit(owner, UUID.randomUUID(), new Spec("synthetic", "v1",
			"{\"synthetic_id\":\"" + UUID.randomUUID() + "\"}", List.of(steps), attempts));
		created.add(job);
		return job;
	}
	private JobModels.Envelope event(JobView job) { return mapper.envelope(job.dispatches().getFirst().id()); }
	private Step step(JobView job) { return mapper.steps(owner, job.id()).getFirst(); }
	private OutboxDispatcher dispatcher() { return new OutboxDispatcher(outbox, new RabbitPublisher(settings, json), UUID.randomUUID()); }
	private void ready(JobModels.Envelope event) {
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=? AND state='PENDING'", event.eventId().toString());
	}
	private void expire(JobView job) {
		db.update("UPDATE job_steps SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RUNNING'", job.id().toString());
	}
	private RabbitConsumer consumer(Channel channel, AtomicInteger executions) {
		return new RabbitConsumer(channel, new JobWorker(jobs, Map.of("probe", lease -> {
			executions.incrementAndGet(); return "{}";
		}), UUID.randomUUID(), json), jobs, json, failure -> { throw new AssertionError("Unexpected consumer failure", failure); }, () -> {});
	}
	private static void deliver(RabbitConsumer consumer, GetResponse message) {
		consumer.handleDelivery("test", message.getEnvelope(), message.getProps(), message.getBody());
	}
	private static GetResponse get(Channel channel, String queue) throws Exception {
		var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (System.nanoTime() < deadline) {
			var response = channel.basicGet(queue, false);
			if (response != null) return response;
			Thread.sleep(25);
		}
		throw new AssertionError("Timed out waiting for a real RabbitMQ delivery");
	}
	private static void until(java.util.function.BooleanSupplier condition, Duration timeout) throws Exception {
		var deadline = System.nanoTime() + timeout.toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() >= deadline) throw new AssertionError("Timed out waiting for durable worker state");
			Thread.sleep(50);
		}
	}
	private static void await(CountDownLatch latch) {
		try { if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test latch timed out"); }
		catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("Test interrupted", interrupted); }
	}
	private record Child(Process process, Path log, String mode) {}
	private Child start(String mode) throws IOException {
		var classpath = System.getProperty("surefire.test.class.path");
		if (classpath == null || classpath.isBlank()) throw new IllegalStateException("Maven test classpath is required");
		var output = Path.of("target", "broker-worker-" + UUID.randomUUID() + ".log");
		var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classpath,
			BrokerProcessProbe.class.getName(), mode, "--offerflow.rabbit.exchange=" + settings.exchange(),
			"--offerflow.rabbit.queue=" + settings.queue(), "--offerflow.rabbit.routing-key=" + settings.routingKey());
		var started = new Child(child.redirectErrorStream(true).redirectOutput(output.toFile()).start(), output, mode);
		children.add(started);
		return started;
	}
	private void finish(Child child, int expected) throws Exception {
		assertThat(child.process().waitFor(35, TimeUnit.SECONDS)).as("Child log: %s", child.log()).isTrue();
		assertThat(child.process().exitValue()).as("Child log: %s", child.log()).isEqualTo(expected);
		record(child);
	}
	private void stop(Child child) throws Exception {
		if (child.process().isAlive()) {
			child.process().destroy();
			if (!child.process().waitFor(10, TimeUnit.SECONDS)) child.process().destroyForcibly();
			assertThat(child.process().waitFor(10, TimeUnit.SECONDS)).as("Child log: %s", child.log()).isTrue();
		}
		record(child);
	}
	private void record(Child child) throws IOException {
		Files.writeString(Path.of(child.log() + ".json"), json.writeValueAsString(Map.of("pid", child.process().pid(),
			"parent_pid", ProcessHandle.current().pid(), "mode", child.mode(), "exit_code", child.process().exitValue())));
	}
	private String ownedBroker() throws Exception {
		var container = System.getenv("OFFERFLOW_TEST_RABBIT_CONTAINER");
		var workspace = System.getenv("OFFERFLOW_TEST_WORKSPACE_ID");
		if (workspace == null || !workspace.matches("[a-f0-9]{12}") || container == null
				|| !container.equals("offerflow-" + workspace + "-jobs-rabbitmq-1")) throw new IllegalStateException("Explicit owned broker identity is required");
		var info = json.readTree(docker("inspect", container, "--format", "{{json .Config.Labels}}"));
		assertThat(info.path("dev.offerflow.workspace").asString()).isEqualTo(workspace);
		assertThat(info.path("com.docker.compose.project").asString()).isEqualTo("offerflow-" + workspace + "-jobs");
		return container;
	}
	private void startBroker(String container) throws Exception {
		docker("start", container);
		var deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (System.nanoTime() < deadline) {
			var health = docker("inspect", container, "--format", "{{.State.Health.Status}}").strip();
			if (health.equals("healthy")) return;
			Thread.sleep(500);
		}
		throw new AssertionError("Owned broker did not recover");
	}
	private String docker(String... arguments) throws Exception {
		var command = new ArrayList<>(List.of("docker", "--context", "desktop-linux"));
		command.addAll(List.of(arguments));
		var process = new ProcessBuilder(command).redirectErrorStream(true).start();
		try {
			assertThat(process.waitFor(40, TimeUnit.SECONDS)).as("Bounded owned-broker control").isTrue();
			var output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
			assertThat(process.exitValue()).as("Owned-broker control failed").isZero();
			return output;
		} finally { if (process.isAlive()) process.destroyForcibly(); }
	}
}
