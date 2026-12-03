package dev.offerflow.reminders;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.reminders.ReminderModels.*;
import static org.assertj.core.api.Assertions.*;

/** Real HTTP/MySQL/RabbitMQ and production worker main; automatic tests never call ReminderMaintenance.scan. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReminderDeliveryIT {
	@Value("${local.server.port}") int port;
	@Autowired ReminderService reminders;
	@Autowired ReminderMapper mapper;
	@Autowired ReminderMaintenance scans;
	@Autowired JobService jobs;
	@Autowired JobMapper jobMapper;
	@Autowired OutboxService outbox;
	@Autowired JdbcTemplate db;
	@Autowired JsonMapper json;
	@Autowired PasswordEncoder passwords;
	@Autowired ApplicationContext applicationContext;
	private Path evidence, workerLog;
	private Process worker;
	private RabbitSettings rabbit;
	private Client alice, bob;
	private int workerNumber;
	private final List<Child> children = new ArrayList<>();
	private final Set<Long> stoppedChildren = new HashSet<>();
	private record Child(Process process, Path log, boolean automatic) {}

	@BeforeAll void boundaries() throws Exception {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).matches("offerflow_upgrade_reminderlive_[a-f0-9]{12}");
		assertThat(System.getenv("OFFERFLOW_ASSETS_ENABLED")).isEqualTo("false");
		assertThat(applicationContext.getBeansOfType(ReminderScheduler.class)).isEmpty();
		evidence = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "reminder-delivery-evidence-");
		Files.writeString(Path.of("target/reminder-delivery-evidence-dir.txt"), evidence.toString());
		rabbit = new RabbitSettings("127.0.0.1", Integer.parseInt(System.getenv("OFFERFLOW_RABBIT_PORT")),
			System.getenv("OFFERFLOW_RABBIT_USERNAME"), System.getenv("OFFERFLOW_RABBIT_PASSWORD"),
			System.getenv("OFFERFLOW_RABBIT_VIRTUALHOST"), "offerflow.reminder.it." + UUID.randomUUID(),
			"offerflow.reminder.it." + UUID.randomUUID(), "reminders");
		assertThat(rabbit.port()).isEqualTo(56777);
		Files.writeString(evidence.resolve("scope.json"), json.writeValueAsString(Map.of("schema",
			db.queryForObject("SELECT DATABASE()", String.class), "queue", rabbit.queue(), "exchange", rabbit.exchange(),
			"scan_modes", "Three explicit-scan adapter tests plus five automatic Quartz JDBC executions; see each method",
			"handler", "production reminder.prepare", "transport", "RabbitPublisher and RabbitConsumer")));
		Files.writeString(Path.of("target/reminder-worker-classpath.txt"), System.getProperty("surefire.test.class.path"));
	}

	@BeforeEach void accounts() throws Exception { alice = new Client(); bob = new Client(); }

	@AfterEach void cleanup() throws Exception {
		stopWorker();
		for (var child : children) stop(child);
		try (var connection = broker(); var channel = connection.createChannel()) {
			// Declaring the owned routes first also makes cleanup safe if a test failed before worker startup.
			channel.exchangeDeclare(rabbit.exchange(), "direct", true);
			channel.exchangeDeclare(rabbit.exchange() + ".rejected", "direct", true);
			channel.queueDeclare(rabbit.queue() + ".rejected", true, false, false, Map.of("x-queue-type", "classic"));
			channel.queueDeclare(rabbit.queue(), true, false, false, Map.of("x-queue-type", "classic",
				"x-dead-letter-exchange", rabbit.exchange() + ".rejected", "x-dead-letter-routing-key", rabbit.routingKey()));
			channel.queueDelete(rabbit.queue()); channel.queueDelete(rabbit.queue() + ".rejected");
			channel.exchangeDelete(rabbit.exchange()); channel.exchangeDelete(rabbit.exchange() + ".rejected");
		}
		for (var client : new Client[]{alice, bob}) {
			if (client == null) continue;
			for (var table : List.of("notifications", "reminder_runs", "interview_reminders", "interview_reminder_settings",
					"outbox_recoveries", "outbox_events", "job_steps", "processing_jobs", "job_input_snapshots",
					"idempotency_records", "calendar_events", "calendar_state", "interviews", "applications")) {
				db.update("DELETE FROM " + table + " WHERE owner_id=?", client.id.toString());
			}
			db.update("DELETE FROM users WHERE id=?", client.id.toString());
			client.http.close();
		}
	}

	@Test void realWorkerCheckpointDuplicatesAndRestartStillRequireOneExplicitAtomicInboxProjection() throws Exception {
		var row = queued();
		startWorker();
		until(() -> jobs.get(alice.id, row.jobId()).state() == JobModels.JobState.COMPLETED, Duration.ofSeconds(25));
		assertThat(noticeCount()).isZero();
		var resultId = jobMapper.steps(alice.id, row.jobId()).getFirst().resultId();
		assertThat(resultId).isNotNull();
		assertThat(scans.scan()).isEqualTo(1);
		var event = event(row);
		var publisher = new RabbitPublisher(rabbit, json);
		for (int n = 0; n < 2; n++) assertThat(publisher.publish(event)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> duplicateReceipts(event.eventId()) >= 2, Duration.ofSeconds(10));
		until(() -> jobMapper.outbox(alice.id, row.jobId()).getFirst().state() == JobModels.PublishState.PUBLISHED, Duration.ofSeconds(10));
		stopWorker();
		assertThat(noticeCount()).isEqualTo(1);
		startWorker();
		assertThat(publisher.publish(event)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		until(() -> duplicateReceipts(event.eventId()) >= 1, Duration.ofSeconds(10));
		assertThat(scans.scan()).isZero();
		assertThat(noticeCount()).isEqualTo(1);
		assertThat(jobMapper.steps(alice.id, row.jobId()).getFirst().attempt()).isEqualTo(1);
		assertThat(jobMapper.steps(alice.id, row.jobId()).getFirst().resultId()).isEqualTo(resultId);
		var response = alice.get("/api/notifications");
		assertStatus(response, 200);
		var notice = json.readTree(response.body()).get("items").get(0);
		assertThat(notice.get("read_at").isNull()).isTrue();
		assertThat(notice.get("application_id").asString()).isEqualTo(alice.application.toString());
		assertThat(json.readTree(bob.get("/api/notifications").body()).get("items").size()).isZero();
		var readPath = "/api/notifications/" + notice.get("id").asString() + "/read";
		assertStatus(bob.write("POST", readPath, null, null), 404);
		var read = alice.write("POST", readPath, null, null);
		assertStatus(read, 200);
		assertThat(json.readTree(alice.write("POST", readPath, null, null).body()).get("read_at"))
			.isEqualTo(json.readTree(read.body()).get("read_at"));
		assertThat(json.readTree(alice.get("/api/notifications/unread-count").body()).get("unread_count").asInt()).isZero();
	}

	@Test void aRealQueuedDeliveryAfterRoundCancellationCannotGenerateAStaleNotice() throws Exception {
		startWorker(); stopWorker();
		var row = queued();
		var event = event(row);
		assertThat(new RabbitPublisher(rabbit, json).publish(event)).isEqualTo(OutboxDispatcher.Confirmation.CONFIRMED);
		try (var connection = broker(); var channel = connection.createChannel()) {
			var queue = channel.queueDeclarePassive(rabbit.queue());
			assertThat(queue.getConsumerCount()).isZero();
			assertThat(queue.getMessageCount()).isEqualTo(1);
		}
		assertStatus(alice.write("PATCH", "/api/applications/" + alice.application + "/interviews/" + alice.interview,
			Map.of("round_name", "Synthetic round", "status", "CANCELLED", "version", 0), null), 200);
		assertThat(mapper.row(alice.id, row.id()).state()).isEqualTo(State.SUPERSEDED);
		startWorker();
		until(() -> jobs.get(alice.id, row.jobId()).state() == JobModels.JobState.FAILED, Duration.ofSeconds(25));
		assertThat(jobMapper.steps(alice.id, row.jobId()).getFirst().lastError()).isEqualTo(JobModels.Failure.PERMANENT_FAILURE);
		assertThat(scans.scan()).isZero();
		assertThat(noticeCount()).isZero();
		assertThat(json.readTree(alice.get("/api/notifications").body()).get("items").size()).isZero();
	}

	@Test void realUnroutablePublicationExhaustsItsBudgetAndExplicitRecoveryRetainsTheOriginalLogicalEvent() throws Exception {
		var row = queued();
		var event = event(row);
		try (var connection = broker(); var channel = connection.createChannel()) {
			channel.exchangeDeclare(rabbit.exchange(), "direct", true);
		}
		var dispatcher = new OutboxDispatcher(outbox, new RabbitPublisher(rabbit, json), UUID.randomUUID());
		for (int n = 0; n < 8; n++) {
			db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=? AND state='PENDING'", event.eventId().toString());
			assertThat(dispatcher.dispatch(event.eventId())).isEqualTo(OutboxDispatcher.Outcome.RETRY_OR_EXHAUSTED);
		}
		assertThat(scans.scan()).isEqualTo(1);
		var failed = mapper.row(alice.id, row.id());
		assertThat(failed.problem()).isEqualTo(Problem.DISPATCH_FAILED);
		assertThat(jobMapper.outbox(alice.id, row.jobId()).getFirst().lastError()).isEqualTo(JobModels.PublishFailure.UNROUTABLE);
		assertThat(dispatcher.dispatch(event.eventId())).isEqualTo(OutboxDispatcher.Outcome.NOT_CLAIMED);
		var key = UUID.randomUUID();
		var path = "/api/reminders/" + row.id() + "/retry";
		assertStatus(bob.write("POST", path, new VersionInput(failed.version()), key), 404);
		assertStatus(alice.write("POST", path, new VersionInput(failed.version()), key), 200);
		assertStatus(alice.write("POST", path, new VersionInput(failed.version()), key), 200);
		startWorker();
		until(() -> jobs.get(alice.id, row.jobId()).state() == JobModels.JobState.COMPLETED, Duration.ofSeconds(25));
		until(() -> jobMapper.outbox(alice.id, row.jobId()).getFirst().state() == JobModels.PublishState.PUBLISHED, Duration.ofSeconds(10));
		assertThat(scans.scan()).isEqualTo(1);
		assertThat(noticeCount()).isEqualTo(1);
		var dispatch = jobMapper.outbox(alice.id, row.jobId()).getFirst();
		assertThat(dispatch.id()).isEqualTo(event.eventId());
		assertThat(dispatch.publishAttempts()).isEqualTo(9);
		assertThat(dispatch.publishLimit()).isEqualTo(16);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_recoveries WHERE event_id=?", Integer.class, event.eventId().toString())).isEqualTo(1);
		assertThat(jobMapper.steps(alice.id, row.jobId()).getFirst().attempt()).isEqualTo(1);
	}

	@Test void automaticJdbcScansAcrossTwoProductionWorkersDeliverOneOwnedNotification() throws Exception {
		var id = configure(alice, alice.interview, jobMapper.now().plusSeconds(3605), List.of(60)).reminders().getFirst().id();
		startWorker(true);
		var second = launch(true);
		until(() -> db.queryForObject("SELECT COUNT(*) FROM QRTZ_SCHEDULER_STATE", Integer.class) == 2, Duration.ofSeconds(15));
		until(() -> noticeCount() == 1, Duration.ofSeconds(40));
		assertThat(mapper.row(alice.id, id).state()).isEqualTo(State.GENERATED);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM reminder_runs WHERE owner_id=?", Integer.class, alice.id.toString())).isEqualTo(1);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM QRTZ_JOB_DETAILS", Integer.class)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM QRTZ_TRIGGERS", Integer.class)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT IS_NONCONCURRENT FROM QRTZ_JOB_DETAILS", String.class)).isEqualTo("1");
		assertThat(db.queryForObject("SELECT REPEAT_INTERVAL FROM QRTZ_SIMPLE_TRIGGERS", Long.class)).isEqualTo(10_000);
		assertThat(db.queryForObject("SELECT MISFIRE_INSTR FROM QRTZ_TRIGGERS", Integer.class)).isEqualTo(2);
		assertThat(Files.readString(workerLog)).contains("JDBC JobStoreTX", "reminder_scan_completed");
		assertThat(Files.readString(second.log())).contains("JDBC JobStoreTX");
		assertThat(json.readTree(alice.get("/api/notifications/unread-count").body()).get("unread_count").asInt()).isEqualTo(1);
		assertThat(json.readTree(bob.get("/api/notifications/unread-count").body()).get("unread_count").asInt()).isZero();
	}

	@Test void automaticRestartRecoversOnlyStillEligibleRemindersAndDoesNotReplayMissedTicks() throws Exception {
		startWorker(true);
		until(() -> db.queryForObject("SELECT COUNT(*) FROM QRTZ_FIRED_TRIGGERS WHERE STATE='EXECUTING'", Integer.class) == 0, Duration.ofSeconds(15));
		stopWorker();
		var persistedJob = db.queryForList("SELECT SCHED_NAME,JOB_NAME,JOB_GROUP,JOB_CLASS_NAME,REQUESTS_RECOVERY FROM QRTZ_JOB_DETAILS");
		long missed = db.queryForObject("SELECT NEXT_FIRE_TIME FROM QRTZ_TRIGGERS", Long.class);
		var now = jobMapper.now();
		var recent = configure(alice, alice.interview, now.plusSeconds(1800), List.of(1440, 60));
		var future = configure(alice, addRound(alice, "Due while stopped"), now.plusSeconds(3602), List.of(60));
		var expired = configure(bob, bob.interview, now.plusSeconds(2), List.of(60));
		var disabledRound = addRound(alice, "Disabled while stopped");
		configure(alice, disabledRound, now.plusSeconds(7200), List.of(1440));
		assertStatus(alice.write("PUT", "/api/applications/" + alice.application + "/interviews/" + disabledRound + "/reminders",
			new SettingsInput(List.of(), 1L), null), 200);
		until(() -> System.currentTimeMillis() > missed + 5500, Duration.ofSeconds(20));
		assertThat(noticeCount()).isZero();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM processing_jobs WHERE owner_id IN (?,?)", Integer.class,
			alice.id.toString(), bob.id.toString())).isZero();
		startWorker(true);
		until(() -> noticeCount() == 2, Duration.ofSeconds(40));
		assertThat(mapper.row(bob.id, expired.reminders().getFirst().id()).state()).isEqualTo(State.EXPIRED);
		assertThat(mapper.row(alice.id, future.reminders().getFirst().id()).state()).isEqualTo(State.GENERATED);
		assertThat(mapper.row(alice.id, recent.reminders().stream().filter(row -> row.offsetMinutes() == 1440).findFirst().orElseThrow().id()).state())
			.isEqualTo(State.COALESCED);
		assertThat(db.queryForList("SELECT SCHED_NAME,JOB_NAME,JOB_GROUP,JOB_CLASS_NAME,REQUESTS_RECOVERY FROM QRTZ_JOB_DETAILS")).isEqualTo(persistedJob);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM QRTZ_TRIGGERS", Integer.class)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM reminder_runs WHERE owner_id IN (?,?)", Integer.class,
			alice.id.toString(), bob.id.toString())).isEqualTo(2);
		assertThat(Files.readAllLines(workerLog).stream().filter(line -> line.contains("\"event\":\"reminder_scan_started\"")).count()).isBetween(1L, 5L);
		Files.writeString(evidence.resolve("restart-misfire.json"), json.writeValueAsString(Map.of(
			"persisted_next_fire_before_restart", missed, "real_misfire_wait_ms", 5500,
			"notifications", 2, "expired", 1, "coalesced", 1, "disabled", 1, "manual_scans", 0)));
	}

	@ParameterizedTest @ValueSource(strings = {"SIGTERM", "SIGKILL", "QUEUE_DELETE"})
	void automaticInterruptedProjectionRecoversCheckpointWithoutRerunningItsHandler(String fault) throws Exception {
		boolean force = fault.equals("SIGKILL");
		var prefix = switch (fault) {
			case "SIGTERM" -> "normal-stop";
			case "SIGKILL" -> "forced-stop";
			case "QUEUE_DELETE" -> "dependency-stop";
			default -> throw new IllegalArgumentException("Unexpected fault mode");
		};
		var reminder = configure(alice, alice.interview, jobMapper.now().plusSeconds(1800), List.of(60)).reminders().getFirst().id();
		startWorker(true);
		until(() -> {
			var row = mapper.row(alice.id, reminder);
			return row.jobId() != null && jobs.get(alice.id, row.jobId()).state() == JobModels.JobState.COMPLETED;
		}, Duration.ofSeconds(30));
		var row = mapper.row(alice.id, reminder);
		var checkpoint = jobMapper.steps(alice.id, row.jobId()).getFirst().resultId();
		assertThat(checkpoint).isNotNull();
		var source = Objects.requireNonNull(db.getDataSource());
		try (var held = source.getConnection()) {
			held.setAutoCommit(false);
			try (var lock = held.prepareStatement("SELECT owner_id FROM calendar_state WHERE owner_id=? FOR UPDATE")) {
				lock.setString(1, alice.id.toString());
				try (var records = lock.executeQuery()) { assertThat(records.next()).isTrue(); }
			}
			assertThat(noticeCount()).isZero();
			until(() -> db.queryForObject("SELECT COUNT(*) FROM QRTZ_FIRED_TRIGGERS WHERE STATE='EXECUTING'", Integer.class) == 1,
				Duration.ofSeconds(20));
			Thread.sleep(150);
			assertThat(db.queryForObject("SELECT COUNT(*) FROM QRTZ_FIRED_TRIGGERS WHERE STATE='EXECUTING'", Integer.class)).isEqualTo(1);
			long stopping = System.nanoTime();
			if (fault.equals("QUEUE_DELETE")) {
				try (var connection = broker(); var channel = connection.createChannel()) { channel.queueDelete(rabbit.queue()); }
			} else if (force) worker.destroyForcibly(); else worker.destroy();
			boolean stoppedInTime = worker.waitFor(8, TimeUnit.SECONDS);
			Files.writeString(evidence.resolve(prefix + ".json"), json.writeValueAsString(Map.of(
				"fault", fault, "stopped_within_8000ms", stoppedInTime,
				"elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopping),
				"calendar_lock_still_held", true, "external_escalation_before_observation", false)));
			assertThat(stoppedInTime).as("Normal stop may not rely on the cleanup's later SIGKILL fallback").isTrue();
			if (!force) assertThat(Files.readString(workerLog))
				.contains("reminder_scan_cancelled", "reminder_scheduler_stopped")
				.doesNotContain("reminder_scan_failed", "reminder_scheduler_stop_timeout");
			if (fault.equals("QUEUE_DELETE")) {
				assertThat(worker.exitValue()).isNotZero();
				assertThat(Files.readString(workerLog)).contains("job_runtime_failed");
			}
			stopWorker();
			held.rollback();
		}
		assertThat(noticeCount()).isZero();
		startWorker(true);
		until(() -> noticeCount() == 1, Duration.ofSeconds(60));
		assertThat(jobMapper.steps(alice.id, row.jobId()).getFirst().resultId()).isEqualTo(checkpoint);
		assertThat(jobMapper.steps(alice.id, row.jobId()).getFirst().attempt()).isEqualTo(1);
		if (force) assertThat(Files.readString(workerLog)).contains("\"recovering\":true");
		assertThat(mapper.row(alice.id, reminder).state()).isEqualTo(State.GENERATED);
		Files.writeString(evidence.resolve(prefix + "-checkpoint.json"), json.writeValueAsString(Map.of(
			"checkpoint", checkpoint, "attempts", 1, "notifications_before_restart", 0, "notifications_after_restart", 1,
			"fault", fault + " owned production worker while Quartz projection waits on a real calendar row lock",
			"manual_scans", 0)));
	}

	private Row queued() throws Exception {
		var setting = configure(alice, alice.interview, jobMapper.now().plusSeconds(1800), List.of(60));
		var id = setting.reminders().getFirst().id();
		assertThat(scans.scan()).isEqualTo(1);
		return mapper.row(alice.id, id);
	}
	private SettingsView configure(Client client, UUID round, Instant start, List<Integer> minutes) throws Exception {
		assertStatus(client.write("POST", "/api/calendar/events", Map.of(
			"title", "Synthetic reminder appointment", "kind", "INTERVIEW", "starts_at", start.toString(),
			"ends_at", start.plusSeconds(900).toString(), "time_zone", "UTC", "application_id", client.application, "interview_id", round), UUID.randomUUID()), 201);
		var response = client.write("PUT", "/api/applications/" + client.application + "/interviews/" + round + "/reminders",
			new SettingsInput(minutes, 0L), null);
		assertStatus(response, 200);
		return json.readValue(response.body(), SettingsView.class);
	}
	private UUID addRound(Client client, String name) {
		var id = UUID.randomUUID();
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,?,'PLANNED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
			id.toString(), client.id.toString(), client.application.toString(), name);
		return id;
	}
	private JobModels.Envelope event(Row row) { return jobMapper.envelope(jobs.get(alice.id, row.jobId()).dispatches().getFirst().id()); }
	private long noticeCount() { return db.queryForObject("SELECT COUNT(*) FROM notifications WHERE owner_id=?", Long.class, alice.id.toString()); }
	private long duplicateReceipts(UUID event) {
		try {
			return Files.readAllLines(workerLog).stream().filter(line -> line.startsWith("{")).map(json::readTree)
				.filter(node -> node.has("event") && node.has("event_id") && node.has("claim")
					&& node.get("event").asString().equals("job_execution") && node.get("event_id").asString().equals(event.toString())
					&& node.get("claim").asString().equals("DUPLICATE")).count();
		} catch (IOException failure) { throw new IllegalStateException(failure); }
	}
	private com.rabbitmq.client.Connection broker() throws Exception {
		var factory = new com.rabbitmq.client.ConnectionFactory();
		factory.setHost(rabbit.host()); factory.setPort(rabbit.port()); factory.setUsername(rabbit.username());
		factory.setPassword(rabbit.password()); factory.setVirtualHost(rabbit.virtualHost()); factory.setAutomaticRecoveryEnabled(false);
		return factory.newConnection("offerflow-reminder-integration");
	}
	private void startWorker() throws Exception { startWorker(false); }
	private void startWorker(boolean automatic) throws Exception {
		assertThat(worker).isNull();
		var child = launch(automatic);
		worker = child.process(); workerLog = child.log();
	}
	private Child launch(boolean automatic) throws Exception {
		var classpath = System.getProperty("surefire.test.class.path");
		assertThat(classpath).isNotBlank();
		var file = evidence.resolve("production-worker-" + (++workerNumber) + ".log");
		var args = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin/java").toString(), "-cp", classpath,
			dev.offerflow.OfferFlowApplication.class.getName(), "--worker", "--spring.profiles.active=integration",
			"--offerflow.rabbit.exchange=" + rabbit.exchange(), "--offerflow.rabbit.queue=" + rabbit.queue(),
			"--offerflow.rabbit.routing-key=" + rabbit.routingKey()));
		if (!automatic) args.add("--offerflow.reminders.scheduling-enabled=false");
		var child = new Child(new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(file.toFile()).start(), file, automatic);
		children.add(child);
		until(() -> {
			assertThat(child.process().isAlive()).as("Production worker exited; inspect %s", file).isTrue();
			try { return Files.readString(file).contains("\"event\":\"job_runtime_ready\""); }
			catch (IOException failure) { throw new IllegalStateException(failure); }
		}, Duration.ofSeconds(35));
		assertThat(Files.readString(file)).contains("\"handler_count\":1");
		if (automatic) assertThat(Files.readString(file)).contains("\"event\":\"reminder_scheduler_ready\"");
		return child;
	}
	private void stopWorker() throws Exception {
		if (worker == null) return;
		for (var child : children) if (child.process() == worker) stop(child);
		worker = null;
	}
	private void stop(Child child) throws Exception {
		if (stoppedChildren.contains(child.process().pid())) return;
		child.process().destroy();
		if (!child.process().waitFor(10, TimeUnit.SECONDS)) child.process().destroyForcibly();
		assertThat(child.process().waitFor(10, TimeUnit.SECONDS)).isTrue();
		Files.writeString(Path.of(child.log() + ".json"), json.writeValueAsString(Map.of(
			"main", "dev.offerflow.OfferFlowApplication --worker", "pid", child.process().pid(), "exit_code", child.process().exitValue(),
			"synthetic_handlers", false, "quartz_enabled", child.automatic())));
		stoppedChildren.add(child.process().pid());
	}
	private static void until(BooleanSupplier ready, Duration timeout) throws Exception {
		long end = System.nanoTime() + timeout.toNanos();
		while (!ready.getAsBoolean()) {
			if (System.nanoTime() >= end) throw new AssertionError("Timed out waiting for real reminder delivery");
			Thread.sleep(100);
		}
	}
	private static void assertStatus(HttpResponse<byte[]> response, int status) { assertThat(response.statusCode()).isEqualTo(status); }

	private final class Client {
		final UUID id = UUID.randomUUID(), application = UUID.randomUUID(), interview = UUID.randomUUID();
		final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
		final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build();
		Client() throws Exception {
			var username = "reminder-" + id;
			var password = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic reminder','UTC',UTC_TIMESTAMP(6))",
				id.toString(), username, passwords.encode(password));
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic reminder','Synthetic role','INTERVIEWING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", application.toString(), id.toString());
			db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Synthetic round','PLANNED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", interview.toString(), id.toString(), application.toString());
			assertStatus(send("POST", "/api/auth/login", ("username=" + username + "&password=" + password).getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/x-www-form-urlencoded", "X-CSRF-TOKEN", csrf())), 200);
		}
		String csrf() throws Exception {
			var response = send("GET", "/api/auth/csrf", null, Map.of());
			assertStatus(response, 200); return json.readTree(response.body()).get("token").asString();
		}
		HttpResponse<byte[]> get(String path) throws Exception { return send("GET", path, null, Map.of("X-Expected-User", id.toString())); }
		HttpResponse<byte[]> write(String method, String path, Object input, UUID key) throws Exception {
			var headers = new HashMap<>(Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", csrf(), "X-Expected-User", id.toString()));
			if (key != null) headers.put("Idempotency-Key", key.toString());
			return send(method, path, input == null ? null : json.writeValueAsBytes(input), headers);
		}
		HttpResponse<byte[]> send(String method, String path, byte[] input, Map<String, String> headers) throws Exception {
			var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
				.method(method, input == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(input));
			headers.forEach(request::header);
			return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		}
	}
}
