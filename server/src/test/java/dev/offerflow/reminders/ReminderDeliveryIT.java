package dev.offerflow.reminders;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.reminders.ReminderModels.*;
import static org.assertj.core.api.Assertions.*;

/** Real HTTP/MySQL/RabbitMQ and production worker main. Explicit scans are not Quartz scheduling evidence. */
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
	private Path evidence, workerLog;
	private Process worker;
	private RabbitSettings rabbit;
	private Client alice, bob;
	private int workerNumber;

	@BeforeAll void boundaries() throws Exception {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).matches("offerflow_upgrade_reminderlive_[a-f0-9]{12}");
		assertThat(System.getenv("OFFERFLOW_ASSETS_ENABLED")).isEqualTo("false");
		evidence = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "reminder-delivery-evidence-");
		Files.writeString(Path.of("target/reminder-delivery-evidence-dir.txt"), evidence.toString());
		rabbit = new RabbitSettings("127.0.0.1", Integer.parseInt(System.getenv("OFFERFLOW_RABBIT_PORT")),
			System.getenv("OFFERFLOW_RABBIT_USERNAME"), System.getenv("OFFERFLOW_RABBIT_PASSWORD"),
			System.getenv("OFFERFLOW_RABBIT_VIRTUALHOST"), "offerflow.reminder.it." + UUID.randomUUID(),
			"offerflow.reminder.it." + UUID.randomUUID(), "reminders");
		assertThat(rabbit.port()).isEqualTo(56777);
		Files.writeString(evidence.resolve("scope.json"), json.writeValueAsString(Map.of("schema",
			db.queryForObject("SELECT DATABASE()", String.class), "queue", rabbit.queue(), "exchange", rabbit.exchange(),
			"automatic_scan", false, "scan_driver", "JUnit invoking production ReminderMaintenance.scan",
			"handler", "production reminder.prepare", "transport", "RabbitPublisher and RabbitConsumer")));
		Files.writeString(Path.of("target/reminder-worker-classpath.txt"), System.getProperty("surefire.test.class.path"));
	}

	@BeforeEach void accounts() throws Exception { alice = new Client(); bob = new Client(); }

	@AfterEach void cleanup() throws Exception {
		stopWorker();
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

	private Row queued() throws Exception {
		var start = jobMapper.now().plusSeconds(1800);
		assertStatus(alice.write("POST", "/api/calendar/events", Map.of(
			"title", "Synthetic reminder appointment", "kind", "INTERVIEW", "starts_at", start.toString(),
			"ends_at", start.plusSeconds(1800).toString(), "time_zone", "UTC", "application_id", alice.application, "interview_id", alice.interview), UUID.randomUUID()), 201);
		var response = alice.write("PUT", "/api/applications/" + alice.application + "/interviews/" + alice.interview + "/reminders",
			new SettingsInput(List.of(60), 0L), null);
		assertStatus(response, 200);
		var id = json.readValue(response.body(), SettingsView.class).reminders().getFirst().id();
		assertThat(scans.scan()).isEqualTo(1);
		return mapper.row(alice.id, id);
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
	private void startWorker() throws Exception {
		assertThat(worker).isNull();
		var classpath = System.getProperty("surefire.test.class.path");
		assertThat(classpath).isNotBlank();
		workerLog = evidence.resolve("production-worker-" + (++workerNumber) + ".log");
		worker = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(), "-cp", classpath,
			dev.offerflow.OfferFlowApplication.class.getName(), "--worker", "--spring.profiles.active=integration",
			"--offerflow.rabbit.exchange=" + rabbit.exchange(), "--offerflow.rabbit.queue=" + rabbit.queue(),
			"--offerflow.rabbit.routing-key=" + rabbit.routingKey())
			.redirectErrorStream(true).redirectOutput(workerLog.toFile()).start();
		until(() -> {
			assertThat(worker.isAlive()).as("Production worker exited; inspect %s", workerLog).isTrue();
			try { return Files.readString(workerLog).contains("\"event\":\"job_runtime_ready\""); }
			catch (IOException failure) { throw new IllegalStateException(failure); }
		}, Duration.ofSeconds(35));
		assertThat(Files.readString(workerLog)).contains("\"handler_count\":1");
	}
	private void stopWorker() throws Exception {
		if (worker == null) return;
		worker.destroy();
		if (!worker.waitFor(10, TimeUnit.SECONDS)) worker.destroyForcibly();
		assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();
		Files.writeString(Path.of(workerLog + ".json"), json.writeValueAsString(Map.of(
			"main", "dev.offerflow.OfferFlowApplication --worker", "pid", worker.pid(), "exit_code", worker.exitValue(),
			"synthetic_handlers", false, "quartz_enabled", false)));
		worker = null;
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
