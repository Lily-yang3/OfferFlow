package dev.offerflow;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.applications.ApplicationModels.Stage;
import dev.offerflow.auth.UserMapper;
import dev.offerflow.calendar.CalendarMapper;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.calendar.CalendarModels;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.jmx.enabled=true")
@ActiveProfiles("integration")
@Import(BusinessApiIT.FixedTime.class)
class BusinessApiIT {
	static final Instant NOW = Instant.parse("2026-01-01T12:00:00.123456Z");
	@Value("${local.server.port}") int port;
	@Autowired UserMapper users;
	@Autowired PasswordEncoder passwords;
	@Autowired JsonMapper json;
	@Autowired JdbcTemplate db;
	@Autowired CalendarService calendarService;
	@Autowired dev.offerflow.jobs.JobService jobs;
	@Autowired dev.offerflow.jobs.OutboxService outbox;
	@Autowired dev.offerflow.jobs.JobMapper jobMapper;
	@Autowired dev.offerflow.reminders.ReminderService reminders;
	@Autowired PlatformTransactionManager transactions;
	@MockitoSpyBean ApplicationMapper applications;
	@MockitoSpyBean CalendarMapper calendar;
	@MockitoSpyBean dev.offerflow.learning.LearningMapper learning;
	Client alice;
	Client bob;

	@TestConfiguration
	static class FixedTime {
		@Bean @Primary Clock testClock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
	}

	@BeforeEach
	void accounts() throws Exception {
		dev.offerflow.evals.EvaluationScope.database(db, "offerflow_test");
		alice = new Client();
		bob = new Client();
	}

	@AfterEach
	void closeClients() {
		if (alice != null) alice.close();
		if (bob != null) bob.close();
	}

	@Test
	void reminderSettingsRequireOwnerCsrfAndCasAndNeverCreateAnAppointmentOrSendOnRead() throws Exception {
		var application = create(alice, "Synthetic reminder settings");
		var rounds = "/api/applications/" + application + "/interviews";
		var round = body(alice.write("POST", rounds, Map.of("round_name", "Reminder round", "status", "PLANNED", "version", 0), null)).get("id").asString();
		var path = rounds + "/" + round + "/reminders";
		var initial = alice.get(path);
		assertStatus(initial, 200);
		assertThat(body(initial).get("minutes").isEmpty()).isTrue();
		assertThat(body(initial).get("reminders").isEmpty()).isTrue();
		assertStatus(bob.get(path), 404);
		assertStatus(bob.write("PUT", path, Map.of("minutes", List.of(60), "version", 0), null), 404);
		assertStatus(alice.writeWithToken("PUT", path, "{\"minutes\":[60],\"version\":0}", null, "invalid-synthetic-token"), 403);
		var stale = bob.send("PUT", path, "{\"minutes\":[60],\"version\":0}", Map.of(
			"Content-Type", "application/json", "X-CSRF-TOKEN", bob.token(), "X-Expected-User", alice.id.toString()));
		assertStatus(stale, 401);
		assertThat(body(stale).get("code").asString()).isEqualTo("SESSION_CHANGED");
		assertThat(body(alice.get(path)).get("version").asLong()).isZero();
		for (var input : List.of(Map.of("minutes", List.of(60, 60), "version", 0),
				Map.of("minutes", List.of(30), "version", 0), Map.of("minutes", List.of(60), "version", -1))) {
			assertStatus(alice.write("PUT", path, input, null), 400);
		}
		var saved = alice.write("PUT", path, Map.of("minutes", List.of(1440, 60), "version", 0), null);
		assertStatus(saved, 200);
		assertThat(body(saved).get("version").asLong()).isEqualTo(1);
		assertStatus(alice.write("PUT", path, Map.of("minutes", List.of(), "version", 0), null), 409);
		assertThat(body(alice.write("PUT", path, Map.of("minutes", List.of(60, 1440), "version", 1), null))).isEqualTo(body(saved));
		assertThat(count("calendar_events", alice.id)).isZero();
		assertThat(body(alice.get("/api/notifications")).get("items").isEmpty()).isTrue();
		assertThat(body(alice.get("/api/notifications/unread-count")).get("unread_count").asLong()).isZero();
		try (var anonymous = HttpClient.newHttpClient()) {
			assertStatus(anonymous.send(request("/api/notifications").GET().build(), HttpResponse.BodyHandlers.ofString()), 401);
		}
	}

	@Test
	void notificationReadsAreExplicitIdempotentOwnedAndKeepTheOriginalPlanAfterCancellation() throws Exception {
		var application = create(alice, "Synthetic notification snapshot");
		var rounds = "/api/applications/" + application + "/interviews";
		var round = body(alice.write("POST", rounds, Map.of("round_name", "Notice round", "status", "PLANNED", "version", 0), null)).get("id").asString();
		var path = rounds + "/" + round + "/reminders";
		var start = jobMapper.now().plusSeconds(1800);
		var appointment = event("INTERVIEW", start.toString(), start.plusSeconds(1800).toString(), "UTC");
		appointment.put("application_id", application); appointment.put("interview_id", round);
		var calendarEvent = createEvent(alice, appointment);
		assertStatus(alice.write("PUT", path, Map.of("minutes", List.of(60), "version", 0), null), 200);
		var reminder = reminders.settings(alice.id, UUID.fromString(application), UUID.fromString(round)).reminders().getFirst();
		assertThat(reminders.advance(alice.id, reminder.id())).isTrue();
		var jobId = db.queryForObject("SELECT job_id FROM interview_reminders WHERE id=?", String.class, reminder.id().toString());
		var job = jobs.get(alice.id, UUID.fromString(jobId));
		var worker = new dev.offerflow.jobs.JobWorker(jobs, Map.of("reminder.prepare", reminders::prepare), UUID.randomUUID(), json);
		assertThat(worker.process(jobMapper.envelope(job.dispatches().getFirst().id())).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		assertThat(reminders.advance(alice.id, reminder.id())).isTrue();
		var inbox = alice.get("/api/notifications?unread=true&limit=1");
		assertStatus(inbox, 200);
		var notice = body(inbox).get("items").get(0);
		assertThat(notice.get("read_at").isNull()).isTrue();
		assertThat(notice.get("company_name").asString()).isEqualTo("Synthetic notification snapshot");
		assertThat(body(alice.get("/api/notifications/unread-count")).get("unread_count").asInt()).isEqualTo(1);
		assertThat(body(bob.get("/api/notifications")).get("items").isEmpty()).isTrue();
		var readPath = "/api/notifications/" + notice.get("id").asString() + "/read";
		assertStatus(bob.write("POST", readPath, null, null), 404);
		assertStatus(alice.writeWithToken("POST", readPath, null, null, "invalid-synthetic-token"), 403);
		var stale = bob.send("POST", readPath, null, Map.of("X-CSRF-TOKEN", bob.token(), "X-Expected-User", alice.id.toString()));
		assertStatus(stale, 401);
		assertThat(body(stale).get("code").asString()).isEqualTo("SESSION_CHANGED");
		assertThat(body(alice.get("/api/notifications/unread-count")).get("unread_count").asInt()).isEqualTo(1);
		assertStatus(alice.get("/api/notifications?limit=51"), 400);
		assertStatus(alice.get("/api/notifications?cursor=not-a-valid-cursor"), 400);
		var read = alice.write("POST", readPath, null, null);
		assertStatus(read, 200);
		assertThat(body(read).get("read_at").isNull()).isFalse();
		assertThat(body(alice.write("POST", readPath, null, null)).get("read_at")).isEqualTo(body(read).get("read_at"));
		assertThat(body(alice.get("/api/notifications?unread=true")).get("items").isEmpty()).isTrue();
		assertThat(body(alice.get("/api/notifications/unread-count")).get("unread_count").asInt()).isZero();
		assertStatus(alice.write("POST", "/api/calendar/events/" + calendarEvent + "/cancel", Map.of("version", 0), null), 200);
		var retained = body(alice.get("/api/notifications")).get("items").get(0);
		assertThat(retained.get("context").asString()).isEqualTo("CANCELLED");
		assertThat(retained.get("starts_at")).isEqualTo(notice.get("starts_at"));
		assertThat(retained.get("read_at")).isEqualTo(body(read).get("read_at"));
	}

	@Test
	void durableJobMetadataAndCancellationPreserveOwnerCsrfAndStaleTabProtection() throws Exception {
		var job = jobs.submit(alice.id, UUID.randomUUID(), new dev.offerflow.jobs.JobModels.Spec(
			"synthetic", "v1", "{\"private\":\"synthetic-job-input\"}", List.of("probe"), 2));
		var path = "/api/jobs/" + job.id();
		var read = alice.get(path);
		assertStatus(read, 200);
		assertThat(body(read).get("state").asString()).isEqualTo("QUEUED");
		assertThat(read.body()).doesNotContain("synthetic-job-input", "result_json", "content_hash");
		assertStatus(bob.get(path), 404);
		assertStatus(bob.write("POST", path + "/cancel", Map.of("version", 0), null), 404);
		assertStatus(alice.writeWithToken("POST", path + "/cancel", "{\"version\":0}", null, "invalid-synthetic-csrf"), 403);
		var staleTab = bob.send("POST", path + "/cancel", "{\"version\":0}",
			Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", bob.token(), "X-Expected-User", alice.id.toString()));
		assertStatus(staleTab, 401);
		assertThat(body(staleTab).get("code").asString()).isEqualTo("SESSION_CHANGED");
		assertThat(jobs.get(alice.id, job.id()).version()).isZero();
		var cancelled = alice.write("POST", path + "/cancel", Map.of("version", 0), null);
		assertStatus(cancelled, 200);
		assertThat(body(cancelled).get("state").asString()).isEqualTo("CANCELLED");
		assertStatus(alice.write("POST", path + "/cancel", Map.of("version", 0), null), 409);
		assertStatus(alice.write("POST", path + "/cancel", Map.of("version", 1), null), 200);
		assertThat(jobs.get(alice.id, job.id()).version()).isEqualTo(1);
		assertStatus(alice.write("POST", path + "/cancel", Map.of("version", -1), null), 400);
		try (var anonymous = HttpClient.newHttpClient()) {
			assertStatus(anonymous.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString()), 401);
		}
	}

	@Test
	void persistedCheckpointAndRetryStatesAreExposedWithoutPretendingTheJobCompleted() throws Exception {
		var job = jobs.submit(alice.id, UUID.randomUUID(), new JobModels.Spec(
			"synthetic-checkpoint-view", "v1", "{\"fixture\":\"status projection\"}", List.of("first", "second"), 2));
		var path = "/api/jobs/" + job.id();
		assertThat(body(alice.get(path)).get("state").asString()).isEqualTo("QUEUED");
		var first = jobs.claim(jobMapper.envelope(job.dispatches().getFirst().id()), UUID.randomUUID()).lease();
		assertThat(jobs.complete(first, "{\"checkpoint\":\"committed\"}")).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var next = jobs.get(alice.id, job.id());
		var checkpoint = next.steps().getFirst().resultId();
		var second = jobs.claim(jobMapper.envelope(next.dispatches().getLast().id()), UUID.randomUUID()).lease();
		assertThat(body(alice.get(path)).get("state").asString()).isEqualTo("RUNNING");
		assertThat(jobs.fail(second, JobModels.Failure.TRANSIENT_FAILURE)).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var waiting = body(alice.get(path));
		assertThat(waiting.get("state").asString()).isEqualTo("RETRY_WAIT");
		assertThat(waiting.get("steps").get(0).get("state").asString()).isEqualTo("COMPLETED");
		assertThat(waiting.get("steps").get(0).get("result_id").asString()).isEqualTo(checkpoint.toString());
		assertThat(waiting.get("steps").get(1).get("last_error").asString()).isEqualTo("TRANSIENT_FAILURE");
		assertThat(waiting.get("steps").get(1).get("result_id").isNull()).isTrue();
		db.update("UPDATE job_steps SET next_attempt_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='RETRY_WAIT'", job.id().toString());
		db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE job_id=? AND state='PENDING'", job.id().toString());
		var retry = jobs.claim(jobMapper.envelope(jobs.get(alice.id, job.id()).dispatches().getLast().id()), UUID.randomUUID()).lease();
		assertThat(retry.checkpoints()).hasSize(1);
		assertThat(retry.checkpoints().getFirst().resultId()).isEqualTo(checkpoint);
		assertThat(jobs.complete(retry, "{\"second\":\"complete\"}")).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var complete = body(alice.get(path));
		assertThat(complete.get("state").asString()).isEqualTo("COMPLETED");
		assertThat(complete.get("steps").get(0).get("attempt").asInt()).isEqualTo(1);
		assertThat(complete.get("steps").get(1).get("attempt").asInt()).isEqualTo(2);
		assertThat(complete.get("steps").get(0).get("result_id").asString()).isEqualTo(checkpoint.toString());
	}

	@Test
	void exhaustedDispatchResumesOnlyThroughExplicitRecoveryWithoutChangingEventOrExecutionBudget() throws Exception {
		var spec = new JobModels.Spec("synthetic", "v1", "{\"outage\":\"" + UUID.randomUUID() + "\"}", List.of("probe"), 2);
		var job = jobs.submit(alice.id, UUID.randomUUID(), spec);
		var eventId = job.dispatches().getFirst().id();
		for (var attempt = 1; attempt <= 8; attempt++) {
			db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=? AND state='PENDING'", eventId.toString());
			var publication = outbox.claim(eventId, UUID.randomUUID());
			assertThat(publication).isNotNull();
			assertThat(outbox.rejected(publication, JobModels.PublishFailure.NACKED)).isTrue();
		}
		var exhausted = jobs.get(alice.id, job.id());
		assertThat(exhausted.state()).isEqualTo(JobModels.JobState.QUEUED);
		assertThat(exhausted.steps().getFirst().attempt()).isZero();
		assertThat(exhausted.dispatches().getFirst().state()).isEqualTo(JobModels.PublishState.FAILED);
		assertThat(exhausted.dispatches().getFirst().publishAttempts()).isEqualTo(8);
		assertThat(outbox.due(100)).doesNotContain(eventId);
		assertThat(outbox.claim(eventId, UUID.randomUUID())).isNull();
		assertThat(jobs.recover(job.id())).isFalse();
		assertThat(jobs.submit(alice.id, UUID.randomUUID(), spec).id()).isEqualTo(job.id());

		var path = "/api/jobs/" + job.id();
		var retryPath = path + "/dispatches/" + eventId + "/retry";
		var response = alice.write("POST", retryPath, Map.of("version", exhausted.version()), null);
		assertStatus(response, 200);
		var recovered = body(response);
		assertThat(recovered.get("version").asLong()).isEqualTo(exhausted.version() + 1);
		assertThat(recovered.get("dispatches").size()).isEqualTo(1);
		assertThat(recovered.get("dispatches").get(0).get("id").asString()).isEqualTo(eventId.toString());
		assertThat(recovered.get("dispatches").get(0).get("publish_attempts").asInt()).isEqualTo(8);
		assertThat(recovered.get("dispatches").get(0).get("publish_limit").asInt()).isEqualTo(16);
		assertStatus(alice.write("POST", retryPath, Map.of("version", exhausted.version()), null), 409);

		var resumed = outbox.claim(eventId, UUID.randomUUID());
		assertThat(resumed).isNotNull();
		assertThat(outbox.confirmed(resumed)).isTrue();
		var lease = jobs.claim(resumed.event(), UUID.randomUUID()).lease();
		assertThat(lease).isNotNull();
		assertThat(jobs.complete(lease, "{\"recovered\":true}")).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var completed = jobs.get(alice.id, job.id());
		assertThat(completed.state()).isEqualTo(JobModels.JobState.COMPLETED);
		assertThat(completed.steps().getFirst().attempt()).isEqualTo(1);
		assertThat(completed.steps().getFirst().maxAttempts()).isEqualTo(2);
		assertThat(completed.dispatches()).hasSize(1);
		assertThat(completed.dispatches().getFirst().publishAttempts()).isEqualTo(9);
		assertStatus(alice.write("POST", retryPath, Map.of("version", completed.version()), null), 409);
		assertThat(jobs.get(alice.id, job.id())).isEqualTo(completed);
		assertThat(body(alice.get(path)).get("state").asString()).isEqualTo("COMPLETED");
	}

	@Test
	void dispatchRecoveryRequiresTheOwnedEventValidCsrfExpectedUserAndCurrentVersion() throws Exception {
		var spec = new JobModels.Spec("synthetic", "v1", "{\"access\":\"" + UUID.randomUUID() + "\"}", List.of("probe"), 2);
		var job = jobs.submit(alice.id, UUID.randomUUID(), spec);
		var other = jobs.submit(bob.id, UUID.randomUUID(), spec);
		var event = job.dispatches().getFirst().id();
		var path = "/api/jobs/" + job.id() + "/dispatches/" + event + "/retry";
		assertStatus(alice.write("POST", path, Map.of("version", 0), null), 409);
		for (var attempt = 1; attempt <= 8; attempt++) {
			db.update("UPDATE outbox_events SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=? AND state='PENDING'", event.toString());
			var publication = outbox.claim(event, UUID.randomUUID());
			assertThat(publication).isNotNull();
			assertThat(outbox.rejected(publication, JobModels.PublishFailure.UNROUTABLE)).isTrue();
		}
		var exhausted = jobs.get(alice.id, job.id());
		assertStatus(bob.write("POST", path, Map.of("version", 0), null), 404);
		var foreignEventPath = "/api/jobs/" + job.id() + "/dispatches/" + other.dispatches().getFirst().id() + "/retry";
		assertStatus(alice.write("POST", foreignEventPath, Map.of("version", 0), null), 404);
		assertStatus(alice.writeWithToken("POST", path, "{\"version\":0}", null, "invalid-synthetic-csrf"), 403);
		var staleTab = bob.send("POST", path, "{\"version\":0}",
			Map.of("Content-Type", "application/json", "X-CSRF-TOKEN", bob.token(), "X-Expected-User", alice.id.toString()));
		assertStatus(staleTab, 401);
		assertThat(body(staleTab).get("code").asString()).isEqualTo("SESSION_CHANGED");
		assertStatus(alice.write("POST", path, Map.of("version", -1), null), 400);
		assertStatus(alice.write("POST", path, Map.of(), null), 400);
		assertThat(jobs.get(alice.id, job.id())).isEqualTo(exhausted);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_recoveries WHERE event_id=?", Long.class, event.toString())).isZero();
		assertStatus(alice.write("POST", path, Map.of("version", 0), null), 200);
		assertStatus(alice.write("POST", path, Map.of("version", 0), null), 409);
		assertStatus(alice.write("POST", path, Map.of("version", 1), null), 409);
		assertThat(db.queryForObject("SELECT owner_id FROM outbox_recoveries WHERE event_id=?", String.class, event.toString())).isEqualTo(alice.id.toString());
		assertThatThrownBy(() -> db.update("""
			INSERT INTO outbox_recoveries (event_id,owner_id,job_id,publish_limit,previous_publish_attempts,previous_error,job_version,request_id,created_at)
			SELECT event_id,?,job_id,24,16,previous_error,job_version,request_id,created_at FROM outbox_recoveries WHERE event_id=?
			""", bob.id.toString(), event.toString())).isInstanceOf(DataIntegrityViolationException.class);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_recoveries WHERE event_id=?", Long.class, event.toString())).isEqualTo(1);
	}

	@Test
	void sessionRotatesProtectsWritesAndIsInvalidAfterLogout() throws Exception {
		try (var anonymous = HttpClient.newHttpClient()) {
			var response = anonymous.send(request("/api/applications").GET().build(), HttpResponse.BodyHandlers.ofString());
			assertStatus(response, 401);
			assertThat(body(response).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		}
		assertThat(alice.beforeLogin.equals(alice.sessionCookie())).as("Login rotates the session identifier").isFalse();
		for (var flag : List.of("httponly", "samesite=lax")) {
			assertThat(alice.loginHeaders.toLowerCase().contains(flag)).as("Session cookie has %s", flag).isTrue();
		}
		assertThat(alice.get("/api/auth/me").body()).doesNotContain("password", "credentials", "authorities");
		var denied = alice.send("POST", "/api/applications", json.writeValueAsString(input("CSRF probe")), Map.of(
			"Content-Type", "application/json", "Idempotency-Key", UUID.randomUUID().toString()));
		assertStatus(denied, 403);
		assertThat(body(denied).get("code").asString()).isEqualTo("CSRF_INVALID");
		assertThat(count("applications", alice.id)).isZero();
		var application = create(alice, "Session replay sentinel");
		var authenticatedCookie = "OFFERFLOW_SESSION=" + alice.sessionCookie();
		var authenticatedCsrf = alice.token();
		try (var replay = HttpClient.newHttpClient()) {
			assertStatus(rawSessionWrite(replay, authenticatedCookie, authenticatedCsrf, alice.id, application, Stage.SUBMITTED, 0), 200);
			assertRevokedSession(replay, "OFFERFLOW_SESSION=" + alice.beforeLogin, alice.beforeLoginCsrf, application);
			assertStatus(replay.send(request("/api/applications/" + application).header("Cookie", authenticatedCookie).GET().build(),
				HttpResponse.BodyHandlers.ofString()), 200);
		}
		assertStatus(alice.write("POST", "/api/auth/logout", null, null), 204);
		assertStatus(alice.get("/api/auth/me"), 401);
		var expiredRead = alice.send("GET", "/api/applications", null, Map.of("X-Expected-User", alice.id.toString()));
		assertStatus(expiredRead, 401);
		assertThat(body(expiredRead).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		var expiredWrite = alice.send("POST", "/api/applications", json.writeValueAsString(input("Expired tab")), Map.of(
			"Content-Type", "application/json", "X-Expected-User", alice.id.toString(),
			"X-CSRF-TOKEN", alice.token(), "Idempotency-Key", UUID.randomUUID().toString()));
		assertStatus(expiredWrite, 401);
		assertThat(body(expiredWrite).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		try (var replay = HttpClient.newHttpClient()) {
			assertRevokedSession(replay, authenticatedCookie, authenticatedCsrf, application);
			assertStatus(alice.login(alice.username, alice.password), 200);
			var currentCookie = "OFFERFLOW_SESSION=" + alice.sessionCookie();
			assertThat(currentCookie.equals(authenticatedCookie)).as("A new login does not restore the logged-out token").isFalse();
			assertStatus(rawSessionWrite(replay, currentCookie, alice.token(), alice.id, application, Stage.OFFER, 1), 200);
			var stillRevoked = replay.send(request("/api/applications/" + application).header("Cookie", authenticatedCookie).GET().build(),
				HttpResponse.BodyHandlers.ofString());
			assertStatus(stillRevoked, 401);
			assertThat(body(stillRevoked).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		}
		assertThat(count("applications", alice.id)).isEqualTo(1);
		assertThat(body(alice.get("/api/applications/" + application)).get("stage").asString()).isEqualTo("OFFER");
	}

	private void assertRevokedSession(HttpClient replay, String cookie, String csrf, String application) throws Exception {
		var before = db.queryForMap("SELECT stage, version, updated_at FROM applications WHERE id = ? AND owner_id = ?",
			application, alice.id.toString());
		var deniedRead = replay.send(request("/api/applications/" + application).header("Cookie", cookie).GET().build(),
			HttpResponse.BodyHandlers.ofString());
		assertStatus(deniedRead, 401);
		assertThat(body(deniedRead).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		assertThat(deniedRead.body()).doesNotContain("Session replay sentinel", "company_name", "job_title");
		var deniedWrite = rawSessionWrite(replay, cookie, csrf, alice.id, application, Stage.OFFER, 1);
		assertStatus(deniedWrite, 403);
		assertThat(body(deniedWrite).get("code").asString()).isEqualTo("CSRF_INVALID");

		// Revocation also invalidates synchronizer CSRF; use a fresh anonymous token to test the auth boundary, not just CSRF.
		var bootstrap = replay.send(request("/api/auth/csrf").header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
		assertThat(bootstrap.statusCode()).as("CSRF bootstrap status").isEqualTo(200);
		var anonymousCookie = bootstrap.headers().allValues("set-cookie").stream().map(value -> value.split(";", 2)[0])
			.filter(value -> value.startsWith("OFFERFLOW_SESSION=")).findFirst()
			.orElseThrow(() -> new AssertionError("Replaying a revoked token must establish a new anonymous session"));
		assertThat(anonymousCookie.equals(cookie)).as("CSRF bootstrap does not revive the revoked session").isFalse();
		var anonymousWrite = rawSessionWrite(replay, anonymousCookie, body(bootstrap).get("token").asString(),
			alice.id, application, Stage.OFFER, 1);
		assertStatus(anonymousWrite, 401);
		assertThat(body(anonymousWrite).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		assertThat(db.queryForMap("SELECT stage, version, updated_at FROM applications WHERE id = ? AND owner_id = ?",
			application, alice.id.toString())).isEqualTo(before);
		assertThat(count("applications", alice.id)).isEqualTo(1);
	}

	private HttpResponse<String> rawSessionWrite(HttpClient replay, String cookie, String csrf, UUID owner,
			String application, Stage stage, long version) throws Exception {
		return replay.send(request("/api/applications/" + application).header("Cookie", cookie)
			.header("X-CSRF-TOKEN", csrf).header("X-Expected-User", owner.toString()).header("Content-Type", "application/json")
			.method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("stage", stage, "version", version)))).build(),
			HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void invalidAndOversizedCredentialsFailWithoutRevealingAnAccount() throws Exception {
		for (var password : List.of("incorrect", "x".repeat(73), "中".repeat(25))) {
			var response = alice.login(alice.username, password);
			assertStatus(response, 401);
			assertThat(body(response).get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
			assertThat(response.body()).doesNotContain(password, alice.username);
		}
		var missing = alice.login("missing-" + UUID.randomUUID(), "incorrect");
		assertStatus(missing, 401);
		assertThat(body(missing).get("message").asString()).isEqualTo("账号或密码不正确。");
	}

	@Test
	void staleTabCannotReadOrWriteUsingAnotherAccountsCookie() throws Exception {
		var headers = Map.of("Content-Type", "application/json", "X-Expected-User", alice.id.toString(),
			"X-CSRF-TOKEN", bob.token(), "Idempotency-Key", UUID.randomUUID().toString());
		var response = bob.send("POST", "/api/applications", json.writeValueAsString(input("Stale tab")), headers);
		assertStatus(response, 401);
		assertThat(body(response).get("code").asString()).isEqualTo("SESSION_CHANGED");
		assertThat(count("applications", bob.id)).isZero();
		assertStatus(bob.send("GET", "/api/applications", null, Map.of("X-Expected-User", alice.id.toString())), 401);
		assertStatus(bob.send("POST", "/api/auth/logout", null,
			Map.of("X-Expected-User", alice.id.toString(), "X-CSRF-TOKEN", bob.token())), 401);
		assertStatus(bob.get("/api/auth/me"), 200);
	}

	@Test
	void foreignApplicationAndEveryNestedResourceReturnUniformNotFound() throws Exception {
		var id = create(alice, "Owned only by A");
		var round = body(alice.write("POST", "/api/applications/" + id + "/interviews",
			Map.of("round_name", "Synthetic first round", "status", "PLANNED", "version", 0), null)).get("id").asString();
		var missing = UUID.randomUUID().toString();
		for (var suffix : List.of("", "/materials", "/history", "/interviews", "/interviews/" + round)) {
			var foreign = bob.get("/api/applications/" + id + suffix);
			var absent = bob.get("/api/applications/" + missing + suffix);
			assertStatus(foreign, 404);
			assertStatus(absent, 404);
			assertThat(body(foreign).get("message")).isEqualTo(body(absent).get("message"));
		}
		assertStatus(bob.write("PATCH", "/api/applications/" + id, Map.of("stage", "OFFER", "version", 1), null), 404);
		assertStatus(bob.write("PUT", "/api/applications/" + id,
			Map.of("company_name", "Bad edit", "job_title", "Role", "stage", "OFFER", "version", 1), null), 404);
		assertStatus(bob.write("POST", "/api/applications/" + id + "/materials",
			Map.of("version", 1, "jd_content", "Bad edit", "resume_content", ""), null), 404);
		assertStatus(bob.write("POST", "/api/applications/" + id + "/interviews",
			Map.of("round_name", "Bad round", "status", "PLANNED", "version", 1), null), 404);
		assertStatus(bob.write("PATCH", "/api/applications/" + id + "/interviews/" + round,
			Map.of("round_name", "Bad round", "status", "CANCELLED", "version", 0), null), 404);
		assertThat(body(bob.get("/api/applications")).get("items").size()).isZero();
		assertThat(body(alice.get("/api/applications/" + id)).get("company_name").asString()).isEqualTo("Owned only by A");
	}

	@Test
	void repeatedCreateKeepsOriginalIdAndStateAndScopesTheKeyByOwner() throws Exception {
		var key = UUID.randomUUID().toString();
		var input = input("Idempotent sample");
		var original = alice.write("POST", "/api/applications", input, key);
		assertStatus(original, 201);
		var id = body(original).get("id").asString();
		assertStatus(alice.write("PATCH", "/api/applications/" + id, Map.of("stage", "OFFER", "version", 0), null), 200);
		var replay = alice.write("POST", "/api/applications", input, key);
		assertStatus(replay, 201);
		assertThat(body(replay)).isEqualTo(body(original));
		assertThat(body(alice.get("/api/applications/" + id)).get("stage").asString()).isEqualTo("OFFER");
		assertStatus(alice.write("POST", "/api/applications", input("Changed content"), key), 409);
		var independent = bob.write("POST", "/api/applications", input, key);
		assertStatus(independent, 201);
		assertThat(body(independent).get("id").asString()).isNotEqualTo(id);
		assertThat(count("applications", alice.id)).isEqualTo(1);
		assertThat(count("jd_snapshots", alice.id)).isEqualTo(1);
	}

	@Test
	void concurrentIdenticalCreatesCommitOneApplicationAndOneSnapshotPair() throws Exception {
		var key = UUID.randomUUID().toString();
		var content = json.writeValueAsString(input("Concurrent create"));
		var token = alice.token();
		var responses = concurrent(
			() -> alice.writeWithToken("POST", "/api/applications", content, key, token),
			() -> alice.writeWithToken("POST", "/api/applications", content, key, token));
		for (var response : responses) assertStatus(response, 201);
		assertThat(body(responses.getFirst())).isEqualTo(body(responses.getLast()));
		assertThat(count("applications", alice.id)).isEqualTo(1);
		assertThat(count("jd_snapshots", alice.id)).isEqualTo(1);
		assertThat(count("resume_versions", alice.id)).isEqualTo(1);
		assertThat(count("idempotency_records", alice.id)).isEqualTo(1);
	}

	@Test
	void concurrentStageChangesHaveOneWinnerAndDoNotLoseAnUpdate() throws Exception {
		var id = create(alice, "Version race");
		var token = alice.token();
		var responses = concurrent(
			() -> alice.writeWithToken("PATCH", "/api/applications/" + id, "{\"stage\":\"OFFER\",\"version\":0}", null, token),
			() -> alice.writeWithToken("PATCH", "/api/applications/" + id, "{\"stage\":\"WITHDRAWN\",\"version\":0}", null, token));
		assertThat(responses.stream().map(HttpResponse::statusCode).toList()).containsExactlyInAnyOrder(200, 409);
		assertThat(body(alice.get("/api/applications/" + id)).get("version").asLong()).isEqualTo(1);
	}

	@Test
	void oldMaterialsRemainUnchangedAndStaleWritesPublishNothing() throws Exception {
		var id = create(alice, "Versioned materials");
		var path = "/api/applications/" + id + "/materials";
		var first = body(alice.get(path)).get("items").get(0);
		assertThat(Instant.parse(first.get("created_at").asString())).isEqualTo(NOW);
		assertStatus(alice.write("POST", path, Map.of("version", 0, "jd_content", "Second JD", "resume_content", "Second resume"), null), 200);
		var history = body(alice.get(path)).get("items");
		assertThat(history.size()).isEqualTo(2);
		assertThat(history.get(1)).isEqualTo(first);
		assertThat(history.get(0).get("jd_content").asString()).isEqualTo("Second JD");
		assertThat(history.get(0).get("jd_snapshot_id")).isNotEqualTo(first.get("jd_snapshot_id"));
		assertStatus(alice.write("POST", path, Map.of("version", 0, "jd_content", "Stale edit", "resume_content", ""), null), 409);
		assertThat(body(alice.get(path)).get("items")).isEqualTo(history);
		var firstPage = body(alice.get(path + "?limit=1"));
		assertThat(firstPage.get("next_before").asInt()).isEqualTo(2);
		assertThat(body(alice.get(path + "?limit=1&before=2")).get("items").get(0)).isEqualTo(first);
	}

	@Test
	void failureAfterTheFirstSnapshotRollsBackClaimApplicationAndAllMaterials() throws Exception {
		var key = UUID.randomUUID().toString();
		var input = input("Rollback probe");
		doThrow(new DataIntegrityViolationException("sensitive-failure-marker")).when(applications)
			.insertResume(eq(alice.id), any(UUID.class), anyString(), any(Instant.class));
		var failure = alice.write("POST", "/api/applications", input, key);
		assertStatus(failure, 500);
		assertThat(failure.body()).doesNotContain("sensitive-failure-marker", "INSERT", "password");
		assertThat(count("applications", alice.id)).isZero();
		assertThat(count("jd_snapshots", alice.id)).isZero();
		assertThat(count("idempotency_records", alice.id)).isZero();
		reset(applications);
		assertStatus(alice.write("POST", "/api/applications", input, key), 201);
	}

	@Test
	void paginationHandlesEqualTimestampsAndTreatsLikeWildcardsLiterally() throws Exception {
		var ids = List.of(create(alice, "100%_! synthetic"), create(alice, "Ordinary sample"), create(alice, "Third sample"));
		var seen = new ArrayList<String>();
		String cursor = null;
		do {
			var page = body(alice.get("/api/applications?limit=1" + (cursor == null ? "" : "&cursor=" + encode(cursor))));
			for (var item : page.get("items")) seen.add(item.get("id").asString());
			cursor = page.get("next_cursor").isNull() ? null : page.get("next_cursor").asString();
			assertThat(seen).hasSizeLessThanOrEqualTo(3);
		} while (cursor != null);
		assertThat(seen).containsExactlyElementsOf(ids.stream().sorted(java.util.Comparator.reverseOrder()).toList());
		for (var term : List.of("%", "_", "!")) {
			var found = body(alice.get("/api/applications?q=" + encode(term))).get("items");
			assertThat(found.size()).isEqualTo(1);
			assertThat(found.get(0).get("company_name").asString()).isEqualTo("100%_! synthetic");
		}
		assertStatus(alice.get("/api/applications?limit=0"), 400);
		assertStatus(alice.get("/api/applications?limit=101"), 400);
		assertStatus(alice.get("/api/applications?cursor=invalid"), 400);
		assertStatus(alice.get("/api/applications?q=" + "a".repeat(101)), 400);
	}

	@Test
	void interviewLocationIsReadableAndEditsRequireTheInterviewVersion() throws Exception {
		var id = create(alice, "Round sample");
		var response = alice.write("POST", "/api/applications/" + id + "/interviews",
			Map.of("round_name", "Technical round", "status", "PLANNED", "notes", "Synthetic notes", "version", 0), null);
		assertStatus(response, 201);
		var location = response.headers().firstValue("location").orElseThrow();
		assertStatus(alice.get(location), 200);
		assertThat(body(alice.get("/api/applications/" + id)).get("version").asLong()).isEqualTo(1);
		var changed = alice.write("PATCH", location,
			Map.of("round_name", "Technical round", "status", "COMPLETED", "version", 0), null);
		assertStatus(changed, 200);
		assertThat(body(changed).get("status").asString()).isEqualTo("COMPLETED");
		assertStatus(alice.write("PATCH", location,
			Map.of("round_name", "Stale round", "status", "CANCELLED", "version", 0), null), 409);
		assertThat(body(alice.get(location)).get("round_name").asString()).isEqualTo("Technical round");
		assertThat(body(alice.get("/api/applications/" + id)).get("version").asLong()).isEqualTo(2);
	}

	@Test
	void followUpDatesAndBothStageWritersPreserveChronologicalHistory() throws Exception {
		var id = create(alice, "Stage audit");
		var path = "/api/applications/" + id;
		assertStatus(alice.write("PUT", path, Map.of("company_name", "Stage audit", "job_title", "Backend intern",
			"stage", "SUBMITTED", "follow_up_date", "2026-12-01", "version", 0), null), 200);
		assertThat(body(alice.get(path)).get("follow_up_date").asString()).isEqualTo("2026-12-01");
		assertStatus(alice.write("PATCH", path, Map.of("stage", "INTERVIEWING", "version", 1), null), 200);
		assertStatus(alice.write("PATCH", path, Map.of("stage", "INTERVIEWING", "version", 2), null), 200);
		var history = body(alice.get(path + "/history")).get("items");
		assertThat(history.size()).isEqualTo(3);
		assertThat(history.get(0).get("from_stage").asString()).isEqualTo("SUBMITTED");
		assertThat(history.get(0).get("to_stage").asString()).isEqualTo("INTERVIEWING");
		assertThat(history.get(2).get("from_stage").isNull()).isTrue();
		assertThat(body(alice.get(path)).get("version").asLong()).isEqualTo(2);
		var page = body(alice.get(path + "/history?limit=1"));
		assertThat(page.get("next_before").asLong()).isEqualTo(2);
		assertThat(body(alice.get(path + "/history?before=2")).get("items").size()).isEqualTo(2);
		assertStatus(alice.write("PUT", path, Map.of("company_name", "Stage audit", "job_title", "Backend intern",
			"stage", "SAVED", "follow_up_date", "0999-12-31", "version", 2), null), 400);
		assertThat(body(alice.get(path)).get("follow_up_date").asString()).isEqualTo("2026-12-01");
	}

	@Test
	void aStageHistoryFailureRollsBackTheStageAndVersionTogether() throws Exception {
		var id = create(alice, "Atomic history");
		var path = "/api/applications/" + id;
		doThrow(new DataIntegrityViolationException("synthetic-history-failure")).when(applications)
			.insertStage(eq(alice.id), eq(UUID.fromString(id)), eq(1L), any(), any(), any());
		assertStatus(alice.write("PATCH", path, Map.of("stage", "OFFER", "version", 0), null), 500);
		assertThat(body(alice.get(path)).get("stage").asString()).isEqualTo("SAVED");
		assertThat(body(alice.get(path)).get("version").asLong()).isZero();
		assertThat(body(alice.get(path + "/history")).get("items").size()).isEqualTo(1);
	}

	@Test
	void invalidInputsHaveStructuredErrorsAndCannotSupplyAnOwner() throws Exception {
		var input = json.writeValueAsString(input("Invalid input probe"));
		var token = alice.token();
		var missingKey = alice.writeWithToken("POST", "/api/applications", input, null, token);
		assertStatus(missingKey, 400);
		var requestId = body(missingKey).get("request_id").asString();
		assertThat(UUID.fromString(requestId).toString()).isEqualTo(requestId);
		assertThat(missingKey.headers().firstValue("X-Request-Id")).contains(requestId);
		assertStatus(alice.writeWithToken("POST", "/api/applications", input, "1-1-1-1-1", token), 400);
		assertStatus(alice.get("/api/applications/1-1-1-1-1"), 400);
		assertStatus(alice.writeWithToken("POST", "/api/applications", input.replace("\"SAVED\"", "0"), UUID.randomUUID().toString(), token), 400);
		assertStatus(alice.writeWithToken("POST", "/api/applications", input.substring(0, input.length() - 1) + ",\"owner_id\":\"" + bob.id + "\"}",
			UUID.randomUUID().toString(), token), 400);
		assertStatus(alice.write("POST", "/api/applications",
			Map.of("company_name", "x".repeat(121), "job_title", "Role", "stage", "SAVED", "jd_content", "", "resume_content", ""), UUID.randomUUID().toString()), 400);
		assertThat(count("applications", alice.id)).isZero();
		var id = create(alice, "Strict versions");
		for (var invalidVersion : List.of("-1", "0.5", "\"0\"", "null")) {
			assertStatus(alice.writeWithToken("PATCH", "/api/applications/" + id,
				"{\"stage\":\"OFFER\",\"version\":" + invalidVersion + "}", null, token), 400);
		}
		assertStatus(alice.write("DELETE", "/api/applications/" + id, null, null), 405);
		assertThat(body(alice.get("/api/applications/" + id)).get("version").asLong()).isZero();
	}

	@Test
	void calendarRetainsUtcUntilExplicitConfirmationAndExistingSessionReadsTheNewZone() throws Exception {
		var original = body(alice.get("/api/calendar/settings"));
		assertThat(original.get("time_zone").asString()).isEqualTo("UTC");
		assertThat(original.get("time_zone_confirmed").asBoolean()).isFalse();
		assertThat(original.get("revision").asLong()).isZero();
		var changed = alice.write("PUT", "/api/calendar/settings", Map.of("time_zone", "Asia/Shanghai", "revision", 0), null);
		assertStatus(changed, 200);
		assertThat(body(changed).get("revision").asLong()).isEqualTo(1);
		assertThat(body(alice.get("/api/auth/me")).get("time_zone").asString()).isEqualTo("Asia/Shanghai");
		assertThat(body(bob.get("/api/auth/me")).get("time_zone").asString()).isEqualTo("UTC");
		assertStatus(alice.write("PUT", "/api/calendar/settings", Map.of("time_zone", "UTC", "revision", 0), null), 409);
		assertStatus(alice.write("PUT", "/api/calendar/settings", Map.of("time_zone", "+08:00", "revision", 1), null), 400);
		assertThat(calendarRevision(alice)).isEqualTo(1);
	}

	@Test
	void fixedEventsWorkWithoutAvailabilityAndOverlapAndStaleReschedulesAreExplicit() throws Exception {
		var first = createEvent(alice, event("INTERVIEW", "2026-12-01T23:00:00+08:00", "2026-12-02T00:00:00+08:00", "Asia/Shanghai"));
		createEvent(alice, event("COURSE", "2026-12-02T00:00:00+08:00", "2026-12-02T01:00:00+08:00", "Asia/Shanghai"));
		var overlap = alice.write("POST", "/api/calendar/events",
			event("EXAM", "2026-12-01T23:30:00+08:00", "2026-12-02T00:30:00+08:00", "Asia/Shanghai"), UUID.randomUUID().toString());
		assertStatus(overlap, 409);
		assertThat(body(overlap).get("code").asString()).isEqualTo("CALENDAR_CONFLICT");
		assertThat(body(overlap).get("details").get("conflict_id").asString()).isEqualTo(first);
		var path = "/api/calendar/events/" + first;
		assertThat(body(alice.get(path)).get("starts_at").asString()).isEqualTo("2026-12-01T15:00:00Z");
		var input = event("INTERVIEW", "2026-12-03T09:00:00Z", "2026-12-03T10:00:00Z", "UTC");
		assertStatus(alice.write("PUT", path, Map.of("event", input, "version", 0), null), 200);
		assertStatus(alice.write("PUT", path, Map.of("event", input, "version", 0), null), 409);
		assertThat(calendarRevision(alice)).isEqualTo(3);
		assertThat(count("availability_windows", alice.id)).isZero();
		assertStatus(alice.write("POST", path + "/cancel", Map.of("version", 1), null), 200);
		assertStatus(alice.write("POST", path + "/cancel", Map.of("version", 2), null), 200);
		assertThat(calendarRevision(alice)).isEqualTo(4);
		assertThat(body(alice.get(path)).get("status").asString()).isEqualTo("CANCELLED");
		assertStatus(alice.write("PUT", path, Map.of("event", input, "version", 2), null), 409);
	}

	@Test
	void preparationRequiresCoverageAndWindowChangesRollbackWhenAlreadyUsed() throws Exception {
		var prep = event("PREPARATION", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		var key = UUID.randomUUID().toString();
		var rejected = alice.write("POST", "/api/calendar/events", prep, key);
		assertStatus(rejected, 409);
		assertThat(body(rejected).get("code").asString()).isEqualTo("OUTSIDE_AVAILABILITY");
		assertThat(calendarRevision(alice)).isZero();
		var window = window("2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z");
		var windowKey = UUID.randomUUID().toString();
		var created = alice.write("POST", "/api/calendar/availability", window, windowKey);
		assertStatus(created, 201);
		assertThat(body(alice.write("POST", "/api/calendar/availability", window, windowKey))).isEqualTo(body(created));
		var windowId = body(created).get("id").asString();
		var result = alice.write("POST", "/api/calendar/events", prep, key);
		assertStatus(result, 201);
		var original = body(alice.get("/api/calendar/availability/" + windowId));
		var conflict = alice.write("POST", "/api/calendar/availability/" + windowId + "/cancel", Map.of("version", 0), null);
		assertStatus(conflict, 409);
		assertThat(body(conflict).get("code").asString()).isEqualTo("AVAILABILITY_IN_USE");
		assertThat(body(alice.get("/api/calendar/availability/" + windowId))).isEqualTo(original);
		assertThat(calendarRevision(alice)).isEqualTo(2);
		assertStatus(alice.write("PUT", "/api/calendar/availability/" + windowId, Map.of("window",
			window("2026-12-01T09:00:00Z", "2026-12-01T09:30:00Z"), "version", 0), null), 409);
		assertThat(body(alice.get("/api/calendar/availability/" + windowId))).isEqualTo(original);
		assertStatus(alice.write("POST", "/api/calendar/events/" + body(result).get("id").asString() + "/cancel", Map.of("version", 0), null), 200);
		assertStatus(alice.write("POST", "/api/calendar/availability/" + windowId + "/cancel", Map.of("version", 0), null), 200);
		assertThat(calendarRevision(alice)).isEqualTo(4);
	}

	@RepeatedTest(8)
	void concurrentOverlappingBookingsHaveExactlyOneWinnerAndOneCommittedRevision() throws Exception {
		var token = alice.token();
		var input = json.writeValueAsString(event("INTERVIEW", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC"));
		var responses = concurrent(
			() -> alice.writeWithToken("POST", "/api/calendar/events", input, UUID.randomUUID().toString(), token),
			() -> alice.writeWithToken("POST", "/api/calendar/events", input, UUID.randomUUID().toString(), token));
		assertThat(responses.stream().map(HttpResponse::statusCode).toList()).containsExactlyInAnyOrder(201, 409);
		assertThat(body(responses.stream().filter(response -> response.statusCode() == 409).findFirst().orElseThrow()).get("code").asString()).isEqualTo("CALENDAR_CONFLICT");
		assertThat(count("calendar_events", alice.id)).isEqualTo(1);
		assertThat(count("idempotency_records", alice.id)).isEqualTo(1);
		assertThat(calendarRevision(alice)).isEqualTo(1);
	}

	@Test
	void concurrentIdenticalCalendarRequestsReplayTheWinnerEvenAfterCancellation() throws Exception {
		var token = alice.token();
		var input = event("EXAM", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		var content = json.writeValueAsString(input);
		var key = UUID.randomUUID().toString();
		var responses = concurrent(
			() -> alice.writeWithToken("POST", "/api/calendar/events", content, key, token),
			() -> alice.writeWithToken("POST", "/api/calendar/events", content, key, token));
		for (var response : responses) assertStatus(response, 201);
		assertThat(body(responses.getFirst())).isEqualTo(body(responses.getLast()));
		var id = body(responses.getFirst()).get("id").asString();
		assertStatus(alice.write("POST", "/api/calendar/events/" + id + "/cancel", Map.of("version", 0), null), 200);
		assertThat(body(alice.write("POST", "/api/calendar/events", input, key)).get("id").asString()).isEqualTo(id);
		assertThat(calendarRevision(alice)).isEqualTo(2);
		var preserved = db.queryForList("SELECT * FROM idempotency_records WHERE owner_id=? ORDER BY idempotency_key", alice.id.toString());
		input.put("title", "Changed");
		var conflict = alice.write("POST", "/api/calendar/events", input, key);
		assertStatus(conflict, 409);
		assertThat(body(conflict).get("code").asString()).isEqualTo("IDEMPOTENCY_CONFLICT");
		assertThat(count("calendar_events", alice.id)).isEqualTo(1);
		assertThat(calendarRevision(alice)).isEqualTo(2);
		assertThat(db.queryForList("SELECT * FROM idempotency_records WHERE owner_id=? ORDER BY idempotency_key", alice.id.toString())).isEqualTo(preserved);
		assertStatus(bob.write("POST", "/api/calendar/events", input, key), 201);
	}

	@Test
	void crossZoneCalendarAndListProjectionsPreserveInstantsAndPureDates() throws Exception {
		var application = create(alice, "Cross-zone synthetic application");
		var path = "/api/applications/" + application;
		assertStatus(alice.write("PUT", path, Map.of("company_name", "Cross-zone synthetic application", "job_title", "Synthetic role",
			"stage", "SUBMITTED", "follow_up_date", "2026-12-01", "version", 0), null), 200);
		var id = createEvent(alice, event("INTERVIEW", "2026-12-01T23:30:00+08:00", "2026-12-02T00:30:00+08:00", "Asia/Shanghai"));
		var stored = body(alice.get("/api/calendar/events/" + id));
		assertThat(stored.get("starts_at").asString()).isEqualTo("2026-12-01T15:30:00Z");
		assertThat(stored.get("ends_at").asString()).isEqualTo("2026-12-01T16:30:00Z");
		assertThat(stored.get("time_zone").asString()).isEqualTo("Asia/Shanghai");
		for (var zone : List.of("Asia/Shanghai", "America/Los_Angeles", "Pacific/Kiritimati")) {
			assertStatus(alice.write("PUT", "/api/calendar/settings", Map.of("time_zone", zone, "revision", calendarRevision(alice)), null), 200);
			var detail = body(alice.get("/api/calendar/events/" + id));
			var calendarView = body(alice.get("/api/calendar?from=2026-12-01T00:00:00Z&to=2026-12-03T00:00:00Z"));
			assertThat(calendarView.get("events").size()).isEqualTo(1);
			assertThat(calendarView.get("events").get(0)).isEqualTo(detail).isEqualTo(stored);
			assertThat(calendarView.get("settings").get("time_zone").asString()).isEqualTo(zone);
			var agendaResponse = alice.get("/api/calendar/events?from=2026-12-01T00:00:00Z&to=2026-12-03T00:00:00Z");
			assertStatus(agendaResponse, 200);
			var agenda = body(agendaResponse).get("items");
			assertThat(agenda.size()).isEqualTo(1);
			assertThat(agenda.get(0)).isEqualTo(detail);
			assertThat(body(alice.get(path)).get("follow_up_date").asString()).isEqualTo("2026-12-01");
			var listed = body(alice.get("/api/applications")).get("items");
			assertThat(listed.size()).isEqualTo(1);
			assertThat(listed.get(0).get("follow_up_date").asString()).isEqualTo("2026-12-01");
			assertThat(db.queryForObject("SELECT follow_up_date FROM applications WHERE id=?", java.sql.Date.class, application).toLocalDate())
				.isEqualTo(java.time.LocalDate.of(2026, 12, 1));
		}
	}

	@Test
	void failureAfterCalendarInsertRollsBackEventIdempotencyAndRevision() throws Exception {
		var input = event("OTHER", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		var key = UUID.randomUUID().toString();
		doThrow(new DataIntegrityViolationException("synthetic-calendar-failure")).when(calendar).advance(alice.id);
		var failed = alice.write("POST", "/api/calendar/events", input, key);
		assertStatus(failed, 500);
		assertThat(failed.body()).doesNotContain("synthetic-calendar-failure", "INSERT", "password");
		assertThat(count("calendar_events", alice.id)).isZero();
		assertThat(count("idempotency_records", alice.id)).isZero();
		assertThat(calendarRevision(alice)).isZero();
		reset(calendar);
		assertStatus(alice.write("POST", "/api/calendar/events", input, key), 201);
		assertThat(calendarRevision(alice)).isEqualTo(1);
	}

	@Test
	void ownerAndApplicationRoundAssociationCannotBeForgedAndBookingsStayAuthoritative() throws Exception {
		var application = create(alice, "Calendar-linked application");
		var another = create(alice, "Other application");
		var roundPath = "/api/applications/" + application + "/interviews";
		var round = body(alice.write("POST", roundPath, Map.of("round_name", "Technical", "status", "PLANNED", "version", 0), null)).get("id").asString();
		var input = event("INTERVIEW", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		input.put("application_id", application);
		input.put("interview_id", round);
		assertStatus(bob.write("POST", "/api/calendar/events", input, UUID.randomUUID().toString()), 404);
		input.put("application_id", another);
		assertStatus(alice.write("POST", "/api/calendar/events", input, UUID.randomUUID().toString()), 404);
		input.put("application_id", application);
		var id = createEvent(alice, input);
		var booking = body(alice.get(roundPath + "/" + round));
		assertThat(booking.get("calendar_event_id").asString()).isEqualTo(id);
		assertThat(booking.get("scheduled_start").asString()).isEqualTo("2026-12-01T09:00:00Z");
		var later = new java.util.HashMap<>(input);
		later.put("starts_at", "2026-12-02T09:00:00Z");
		later.put("ends_at", "2026-12-02T10:00:00Z");
		var duplicate = alice.write("POST", "/api/calendar/events", later, UUID.randomUUID().toString());
		assertStatus(duplicate, 409);
		assertThat(body(duplicate).get("code").asString()).isEqualTo("INTERVIEW_ALREADY_SCHEDULED");
		assertStatus(bob.get("/api/calendar/events/" + id), 404);
		assertStatus(bob.write("PUT", "/api/calendar/events/" + id, Map.of("event", later, "version", 0), null), 404);
		assertStatus(bob.write("POST", "/api/calendar/events/" + id + "/cancel", Map.of("version", 0), null), 404);
		assertStatus(alice.write("PUT", "/api/calendar/events/" + id, Map.of("event", later, "version", 0), null), 200);
		assertThat(body(alice.get(roundPath + "/" + round)).get("scheduled_start").asString()).isEqualTo("2026-12-02T09:00:00Z");
		var beforeRound = body(alice.get(roundPath + "/" + round));
		var beforeEvent = body(alice.get("/api/calendar/events/" + id));
		var beforeApplication = body(alice.get("/api/applications/" + application));
		doThrow(new DataIntegrityViolationException("synthetic-round-cancellation-failure")).when(calendar).advance(alice.id);
		assertStatus(alice.write("PATCH", roundPath + "/" + round,
			Map.of("round_name", "Technical", "status", "CANCELLED", "version", 0), null), 500);
		assertThat(body(alice.get(roundPath + "/" + round))).isEqualTo(beforeRound);
		assertThat(body(alice.get("/api/calendar/events/" + id))).isEqualTo(beforeEvent);
		assertThat(body(alice.get("/api/applications/" + application))).isEqualTo(beforeApplication);
		assertThat(calendarRevision(alice)).isEqualTo(2);
		reset(calendar);
		assertStatus(alice.write("PATCH", roundPath + "/" + round,
			Map.of("round_name", "Technical", "status", "CANCELLED", "version", 0), null), 200);
		assertThat(body(alice.get("/api/calendar/events/" + id)).get("status").asString()).isEqualTo("CANCELLED");
		assertThat(body(alice.get(roundPath + "/" + round)).get("calendar_event_id").isNull()).isTrue();
		assertThat(calendarRevision(alice)).isEqualTo(3);
	}

	@Test
	void concurrentRoundCancellationAndBookingCannotLeaveAnActiveBookingOnACancelledRound() throws Exception {
		var application = create(alice, "Round cancellation race");
		var round = body(alice.write("POST", "/api/applications/" + application + "/interviews",
			Map.of("round_name", "Technical", "status", "PLANNED", "version", 0), null)).get("id").asString();
		var input = event("INTERVIEW", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		input.put("application_id", application); input.put("interview_id", round);
		var token = alice.token();
		var responses = concurrent(
			() -> alice.writeWithToken("POST", "/api/calendar/events", json.writeValueAsString(input), UUID.randomUUID().toString(), token),
			() -> alice.writeWithToken("PATCH", "/api/applications/" + application + "/interviews/" + round,
				"{\"round_name\":\"Technical\",\"status\":\"CANCELLED\",\"version\":0}", null, token));
		assertStatus(responses.getLast(), 200);
		assertThat(responses.getFirst().statusCode()).isIn(201, 409);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM calendar_events WHERE owner_id = ? AND status = 'SCHEDULED'", Long.class, alice.id.toString())).isZero();
	}

	@Test
	void calendarHttpRejectsDstGapsWrongOffsetsMissingCsrfAndExcessiveRanges() throws Exception {
		assertStatus(alice.write("POST", "/api/calendar/events",
			event("INTERVIEW", "2026-03-08T02:30:00-05:00", "2026-03-08T04:00:00-04:00", "America/New_York"), UUID.randomUUID().toString()), 400);
		createEvent(alice, event("EXAM", "2026-11-01T01:00:00-04:00", "2026-11-01T01:30:00-04:00", "America/New_York"));
		createEvent(alice, event("EXAM", "2026-11-01T01:00:00-05:00", "2026-11-01T01:30:00-05:00", "America/New_York"));
		var range = "/api/calendar?from=2026-11-01T05:30:00Z&to=2026-11-01T06:30:00Z";
		var page = body(alice.get(range));
		assertThat(page.get("events").size()).isEqualTo(1);
		assertThat(page.get("events").get(0).get("starts_at").asString()).isEqualTo("2026-11-01T06:00:00Z");
		assertThat(body(bob.get(range)).get("events").size()).isZero();
		assertStatus(alice.get("/api/calendar?from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z"), 400);
		assertStatus(alice.send("POST", "/api/calendar/events", json.writeValueAsString(event("EXAM",
			"2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC")), Map.of("Content-Type", "application/json",
			"Idempotency-Key", UUID.randomUUID().toString())), 403);
		assertThat(calendarRevision(alice)).isEqualTo(2);
	}

	@Test
	void availabilityOwnershipVersionsAndPreparationDeadlineRemainEnforced() throws Exception {
		var response = alice.write("POST", "/api/calendar/availability", window("2026-12-01T09:00:00Z", "2026-12-01T12:00:00Z"), UUID.randomUUID().toString());
		assertStatus(response, 201);
		var id = body(response).get("id").asString();
		assertStatus(bob.get("/api/calendar/availability/" + id), 404);
		assertStatus(bob.write("POST", "/api/calendar/availability/" + id + "/cancel", Map.of("version", 0), null), 404);
		assertStatus(bob.write("PUT", "/api/calendar/availability/" + id, Map.of("window", window("2026-12-01T09:00:00Z", "2026-12-01T11:00:00Z"), "version", 0), null), 404);
		assertStatus(alice.write("PUT", "/api/calendar/availability/" + id, Map.of("window", window("2026-12-01T09:00:00Z", "2026-12-01T11:00:00Z"), "version", 0), null), 200);
		assertStatus(alice.write("POST", "/api/calendar/availability/" + id + "/cancel", Map.of("version", 0), null), 409);
		var prep = event("PREPARATION", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		prep.put("deadline_at", "2026-12-01T09:59:00Z");
		var invalid = alice.write("POST", "/api/calendar/events", prep, UUID.randomUUID().toString());
		assertStatus(invalid, 400);
		assertThat(body(invalid).get("code").asString()).isEqualTo("AFTER_DEADLINE");
		prep.put("deadline_at", "2026-12-01T10:00:00Z");
		createEvent(alice, prep);
		assertThat(calendarRevision(alice)).isEqualTo(3);
	}

	@RepeatedTest(8)
	void concurrentPreparationAndWindowRemovalCannotCommitAnUncoveredPreparation() throws Exception {
		var response = alice.write("POST", "/api/calendar/availability", window("2026-12-01T09:00:00Z", "2026-12-01T11:00:00Z"), UUID.randomUUID().toString());
		assertStatus(response, 201);
		var id = body(response).get("id").asString();
		var token = alice.token();
		var responses = concurrent(
			() -> alice.writeWithToken("POST", "/api/calendar/events", json.writeValueAsString(
				event("PREPARATION", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC")), UUID.randomUUID().toString(), token),
			() -> alice.writeWithToken("POST", "/api/calendar/availability/" + id + "/cancel", "{\"version\":0}", null, token));
		var preparationWon = responses.getFirst().statusCode() == 201;
		assertStatus(responses.getFirst(), preparationWon ? 201 : 409);
		assertStatus(responses.getLast(), preparationWon ? 409 : 200);
		assertThat(count("calendar_events", alice.id)).isEqualTo(preparationWon ? 1 : 0);
		assertThat(body(alice.get("/api/calendar/availability/" + id)).get("status").asString())
			.isEqualTo(preparationWon ? "SCHEDULED" : "CANCELLED");
		assertThat(calendarRevision(alice)).isEqualTo(2);
	}

	@RepeatedTest(8)
	void concurrentFirstTimezoneConfirmationsSerializeWithoutLockingTheUserRowExclusively() throws Exception {
		var token = alice.token();
		var responses = concurrent(
			() -> alice.writeWithToken("PUT", "/api/calendar/settings", "{\"time_zone\":\"Asia/Shanghai\",\"revision\":0}", null, token),
			() -> alice.writeWithToken("PUT", "/api/calendar/settings", "{\"time_zone\":\"America/New_York\",\"revision\":0}", null, token));
		assertThat(responses.stream().map(HttpResponse::statusCode).toList()).containsExactlyInAnyOrder(200, 409);
		var winner = body(responses.stream().filter(response -> response.statusCode() == 200).findFirst().orElseThrow()).get("time_zone").asString();
		assertThat(body(alice.get("/api/auth/me")).get("time_zone").asString()).isEqualTo(winner);
		assertThat(calendarRevision(alice)).isEqualTo(1);
		assertStatus(alice.write("POST", "/api/auth/logout", null, null), 204);
		var login = alice.login(alice.username, alice.password);
		assertStatus(login, 200);
		assertThat(body(login).get("time_zone").asString()).isEqualTo(winner);
	}

	@Test
	void unifiedServiceValidatesInputAndReadsCurrentAvailabilityEvenInsideAnOlderRepeatableReadSnapshot() throws Exception {
		var start = OffsetDateTime.parse("2026-12-01T09:00:00Z");
		var end = start.plusHours(1);
		assertThatThrownBy(() -> calendarService.createEvent(alice.id, UUID.randomUUID(),
			new CalendarModels.EventInput(" ", CalendarModels.Kind.OTHER, start, end, "UTC", null, null, null, null, null)))
			.isInstanceOf(jakarta.validation.ConstraintViolationException.class);
		var window = calendarService.createWindow(alice.id, UUID.randomUUID(), new CalendarModels.WindowInput("Available", start, end, "UTC"));
		var transaction = new TransactionTemplate(transactions);
		transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		var preparation = new CalendarModels.EventInput("Preparation", CalendarModels.Kind.PREPARATION, start, end, "UTC", null, null, null, null, null);
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			transaction.executeWithoutResult(status -> {
				assertThat(db.queryForObject("SELECT COUNT(*) FROM availability_windows WHERE owner_id = ? AND status = 'SCHEDULED'", Long.class, alice.id.toString())).isEqualTo(1);
				try {
					executor.submit(() -> calendarService.cancelWindow(alice.id, window.id(), new CalendarModels.VersionInput(0L))).get(10, TimeUnit.SECONDS);
				} catch (Exception error) { throw new AssertionError("Concurrent window cancellation failed", error); }
				assertThatThrownBy(() -> calendarService.createEvent(alice.id, UUID.randomUUID(), preparation))
					.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("OUTSIDE_AVAILABILITY"));
				status.setRollbackOnly();
			});
			var replacement = calendarService.createWindow(alice.id, UUID.randomUUID(), new CalendarModels.WindowInput("Replacement", start, end, "UTC"));
			transaction.executeWithoutResult(status -> {
				assertThat(count("calendar_events", alice.id)).isZero();
				try {
					executor.submit(() -> calendarService.createEvent(alice.id, UUID.randomUUID(), preparation)).get(10, TimeUnit.SECONDS);
				} catch (Exception error) { throw new AssertionError("Concurrent preparation creation failed", error); }
				assertThatThrownBy(() -> calendarService.cancelWindow(alice.id, replacement.id(), new CalendarModels.VersionInput(0L)))
					.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("AVAILABILITY_IN_USE"));
				status.setRollbackOnly();
			});
			assertThat(calendarService.window(alice.id, replacement.id()).status()).isEqualTo(CalendarModels.Status.SCHEDULED);
		}
		assertThat(count("calendar_events", alice.id)).isEqualTo(1);
		assertThat(calendarRevision(alice)).isEqualTo(4);
	}

	@Test
	void learningQuestionsKeepOriginalAnswersAndAppendIdempotentOwnedRevisions() throws Exception {
		var application = create(alice, "Question source");
		var round = body(alice.write("POST", "/api/applications/" + application + "/interviews",
			Map.of("round_name", "Completed source round", "status", "COMPLETED", "version", 0), null)).get("id").asString();
		var input = Map.of("question", "  Explain isolation?\n", "original_answer", "  Synthetic wrong answer\n\n",
			"source", "Synthetic round notes", "application_id", application, "interview_id", round);
		var key = UUID.randomUUID().toString();
		var response = alice.write("POST", "/api/learning/questions", input, key);
		assertStatus(response, 201);
		var id = body(response).get("id").asString();
		assertThat(body(alice.write("POST", "/api/learning/questions", input, key))).isEqualTo(body(response));
		var path = "/api/learning/questions/" + id;
		var revisionKey = UUID.randomUUID().toString();
		var first = Map.of("version", 0, "answer", "  First user revision\n", "notes", "Not a model answer");
		var answer = alice.write("POST", path + "/answers", first, revisionKey);
		assertStatus(answer, 201);
		assertStatus(alice.write("POST", path + "/answers", Map.of("version", 1, "answer", "Second revision"), UUID.randomUUID().toString()), 201);
		assertThat(body(alice.write("POST", path + "/answers", first, revisionKey))).isEqualTo(body(answer));
		assertStatus(alice.write("POST", path + "/answers", Map.of("version", 2, "answer", "Changed same key"), revisionKey), 409);
		var original = body(alice.get(path));
		assertThat(original.get("original_answer").asString()).isEqualTo(input.get("original_answer"));
		assertThat(original.get("question").asString()).isEqualTo(input.get("question"));
		assertThat(original.get("version").asLong()).isEqualTo(2);
		var page = body(alice.get(path + "/answers?limit=1"));
		assertThat(page.get("items").size()).isEqualTo(1);
		assertThat(page.get("next_before").asLong()).isEqualTo(2);
		var older = body(alice.get(path + "/answers?limit=1&before=2"));
		assertThat(older.get("items").get(0).get("answer").asString()).isEqualTo(first.get("answer"));
		assertThat(older.get("next_before").isNull()).isTrue();
		for (var suffix : List.of("", "/answers", "/answers/" + body(answer).get("id").asString())) {
			assertStatus(bob.get(path + suffix), 404);
		}
		assertStatus(bob.write("POST", path + "/answers", Map.of("version", 2, "answer", "Foreign"), UUID.randomUUID().toString()), 404);
		assertStatus(bob.write("POST", "/api/learning/questions", input, UUID.randomUUID().toString()), 404);
		assertThat(body(bob.get("/api/learning/questions")).get("items").size()).isZero();
	}

	@Test
	void learningQuestionSourcesAndSchemaRejectCrossApplicationAndFakeAiFields() throws Exception {
		var first = create(alice, "First source");
		var second = create(alice, "Second source");
		var round = body(alice.write("POST", "/api/applications/" + first + "/interviews",
			Map.of("round_name", "Source round", "status", "PLANNED", "version", 0), null)).get("id").asString();
		assertStatus(alice.write("POST", "/api/learning/questions", Map.of("question", "Q", "original_answer", "",
			"application_id", second, "interview_id", round), UUID.randomUUID().toString()), 404);
		assertStatus(alice.write("POST", "/api/learning/questions", Map.of("question", "Q", "original_answer", "", "interview_id", round), UUID.randomUUID().toString()), 400);
		assertStatus(alice.write("POST", "/api/learning/questions", Map.of("question", "Q", "original_answer", "", "ai_suggestion", true), UUID.randomUUID().toString()), 400);
		assertStatus(alice.write("POST", "/api/learning/tasks", Map.of("title", "Task", "status", "COMPLETED"), UUID.randomUUID().toString()), 400);
		assertStatus(alice.write("POST", "/api/learning/tasks", Map.of("title", "Task", "owner_id", bob.id), UUID.randomUUID().toString()), 400);
		var question = createQuestion(alice, first);
		assertStatus(alice.write("POST", "/api/learning/tasks", Map.of("title", "Task", "question_id", question, "application_id", second), UUID.randomUUID().toString()), 400);
		assertStatus(bob.write("POST", "/api/learning/tasks", Map.of("title", "Task", "question_id", question), UUID.randomUUID().toString()), 404);
		assertThatThrownBy(() -> db.update("INSERT INTO learning_tasks (id,owner_id,title,question_id,created_at,updated_at) VALUES (?,?,?, ?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
			UUID.randomUUID().toString(), bob.id.toString(), "Foreign FK probe", question)).isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void learningCompletionIsAppendOnlyRepeatSafeAndReopeningRetainsHistory() throws Exception {
		var task = createTask(alice, Map.of("title", "Repeat practice", "notes", "Original plan"));
		var path = "/api/learning/tasks/" + task;
		var completed = alice.write("PATCH", path + "/status", Map.of("status", "COMPLETED", "version", 0, "actual_minutes", 30, "completion_notes", "First practice"), null);
		assertStatus(completed, 200);
		assertThat(body(completed).get("completion_count").asLong()).isEqualTo(1);
		assertStatus(alice.write("PATCH", path + "/status", Map.of("status", "COMPLETED", "version", 0), null), 409);
		var replay = Map.of("status", "COMPLETED", "version", 1, "actual_minutes", 30, "completion_notes", "First practice");
		assertStatus(alice.write("PATCH", path + "/status", replay, null), 200);
		assertStatus(alice.write("PATCH", path + "/status", Map.of("status", "COMPLETED", "version", 1, "actual_minutes", 99), null), 409);
		assertThat(body(alice.get(path + "/completions")).get("items").size()).isEqualTo(1);
		assertStatus(alice.write("PUT", path, Map.of("title", "Edited title", "version", 1), null), 200);
		assertStatus(alice.write("PATCH", path + "/status", Map.of("status", "IN_PROGRESS", "version", 2), null), 200);
		assertStatus(alice.write("PATCH", path + "/status", Map.of("status", "COMPLETED", "version", 3, "actual_minutes", 20), null), 200);
		var facts = body(alice.get(path + "/completions?limit=1"));
		assertThat(facts.get("next_before").asLong()).isEqualTo(4);
		assertThat(facts.get("items").get(0).get("actual_minutes").asInt()).isEqualTo(20);
		var earlier = body(alice.get(path + "/completions?before=4"));
		assertThat(earlier.get("items").size()).isEqualTo(1);
		assertThat(earlier.get("items").get(0).get("notes").asString()).isEqualTo("First practice");
		assertThat(body(alice.get(path)).get("completion_count").asLong()).isEqualTo(2);
		assertThat(body(alice.get("/api/learning/tasks?status=OPEN")).get("items").size()).isZero();
		for (var suffix : List.of("", "/completions")) assertStatus(bob.get(path + suffix), 404);
		assertStatus(bob.write("PUT", path, Map.of("title", "Foreign edit", "version", 4), null), 404);
		assertStatus(bob.write("PATCH", path + "/status", Map.of("status", "CANCELLED", "version", 4), null), 404);
	}

	@Test
	void learningCreationAndCompletionFailuresRollbackClaimsStateAndFacts() throws Exception {
		var key = UUID.randomUUID().toString();
		var input = Map.of("title", "Rollback task");
		doThrow(new DataIntegrityViolationException("synthetic-task-failure")).when(learning).insertTask(eq(alice.id), any(), any(), any());
		assertStatus(alice.write("POST", "/api/learning/tasks", input, key), 500);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM learning_tasks WHERE owner_id=?", Long.class, alice.id.toString())).isZero();
		assertThat(count("idempotency_records", alice.id)).isZero();
		reset(learning);
		var created = alice.write("POST", "/api/learning/tasks", input, key);
		assertStatus(created, 201);
		var id = body(created).get("id").asString();
		doThrow(new DataIntegrityViolationException("synthetic-completion-failure")).when(learning).insertCompletion(eq(alice.id), any(), anyLong(), any(), any());
		var failed = alice.write("PATCH", "/api/learning/tasks/" + id + "/status", Map.of("status", "COMPLETED", "version", 0), null);
		assertStatus(failed, 500);
		assertThat(failed.body()).doesNotContain("synthetic-completion-failure", "INSERT");
		var current = body(alice.get("/api/learning/tasks/" + id));
		assertThat(current.get("version").asLong()).isZero();
		assertThat(current.get("status").asString()).isEqualTo("PENDING");
		assertThat(current.get("completion_count").asLong()).isZero();
		reset(learning);
		assertStatus(alice.write("PATCH", "/api/learning/tasks/" + id + "/status", Map.of("status", "COMPLETED", "version", 0), null), 200);
	}

	@Test
	void learningTaskBookingUsesCalendarRulesAndReflectsRescheduleCancellationAndRollback() throws Exception {
		var application = create(alice, "Preparation role");
		var question = createQuestion(alice, application);
		var task = createTask(alice, Map.of("title", "Practice", "application_id", application, "question_id", question));
		var path = "/api/learning/tasks/" + task;
		var input = event("PREPARATION", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		input.put("learning_task_id", task); input.put("application_id", application);
		var uncovered = alice.write("POST", "/api/calendar/events", input, UUID.randomUUID().toString());
		assertStatus(uncovered, 409);
		assertThat(body(uncovered).get("code").asString()).isEqualTo("OUTSIDE_AVAILABILITY");
		assertStatus(alice.write("POST", "/api/calendar/availability", window("2026-12-01T09:00:00Z", "2026-12-01T12:00:00Z"), UUID.randomUUID().toString()), 201);
		var event = createEvent(alice, input);
		var before = body(alice.get(path));
		assertThat(before.get("calendar_event_id").asString()).isEqualTo(event);
		assertThat(before.get("completion_count").asLong()).isZero();
		input.put("starts_at", "2026-12-01T10:00:00Z"); input.put("ends_at", "2026-12-01T11:00:00Z");
		var duplicate = alice.write("POST", "/api/calendar/events", input, UUID.randomUUID().toString());
		assertStatus(duplicate, 409);
		assertThat(body(duplicate).get("code").asString()).isEqualTo("TASK_ALREADY_SCHEDULED");
		assertStatus(alice.write("PUT", "/api/calendar/events/" + event, Map.of("event", input, "version", 0), null), 200);
		assertThat(body(alice.get(path)).get("scheduled_start").asString()).isEqualTo(input.get("starts_at"));
		doThrow(new DataIntegrityViolationException("synthetic-task-cancel-failure")).when(calendar).advance(alice.id);
		assertStatus(alice.write("PATCH", path + "/status", Map.of("status", "CANCELLED", "version", 0), null), 500);
		assertThat(body(alice.get(path)).get("status").asString()).isEqualTo("PENDING");
		assertThat(body(alice.get("/api/calendar/events/" + event)).get("status").asString()).isEqualTo("SCHEDULED");
		assertThat(calendarRevision(alice)).isEqualTo(3);
		reset(calendar);
		assertStatus(alice.write("PATCH", path + "/status", Map.of("status", "CANCELLED", "version", 0), null), 200);
		assertThat(body(alice.get(path)).get("calendar_event_id").isNull()).isTrue();
		assertThat(body(alice.get("/api/calendar/events/" + event)).get("status").asString()).isEqualTo("CANCELLED");
		assertThat(calendarRevision(alice)).isEqualTo(4);
		assertStatus(alice.write("POST", "/api/calendar/events", input, UUID.randomUUID().toString()), 409);
		assertStatus(bob.write("POST", "/api/calendar/events", input, UUID.randomUUID().toString()), 404);
	}

	@RepeatedTest(3)
	void learningConcurrentCancelAndBookingNeverLeaveACancelledTaskWithAnActiveEvent() throws Exception {
		var task = createTask(alice, Map.of("title", "Cancel/booking race"));
		assertStatus(alice.write("POST", "/api/calendar/availability", window("2026-12-01T09:00:00Z", "2026-12-01T11:00:00Z"), UUID.randomUUID().toString()), 201);
		var input = event("PREPARATION", "2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "UTC");
		input.put("learning_task_id", task);
		var token = alice.token();
		var responses = concurrent(
			() -> alice.writeWithToken("POST", "/api/calendar/events", json.writeValueAsString(input), UUID.randomUUID().toString(), token),
			() -> alice.writeWithToken("PATCH", "/api/learning/tasks/" + task + "/status", "{\"status\":\"CANCELLED\",\"version\":0}", null, token));
		assertStatus(responses.getLast(), 200);
		assertThat(responses.getFirst().statusCode()).isIn(201, 409);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM calendar_events WHERE owner_id=? AND status='SCHEDULED'", Long.class, alice.id.toString())).isZero();
	}

	@Test
	void learningConcurrentAnswersAndCompletionsHaveOneVersionWinnerAndOneFact() throws Exception {
		var question = createQuestion(alice, null);
		var task = createTask(alice, Map.of("title", "Concurrent completion"));
		var token = alice.token();
		var answers = concurrent(
			() -> alice.writeWithToken("POST", "/api/learning/questions/" + question + "/answers", "{\"version\":0,\"answer\":\"First\"}", UUID.randomUUID().toString(), token),
			() -> alice.writeWithToken("POST", "/api/learning/questions/" + question + "/answers", "{\"version\":0,\"answer\":\"Second\"}", UUID.randomUUID().toString(), token));
		assertThat(answers.stream().map(HttpResponse::statusCode)).containsExactlyInAnyOrder(201, 409);
		var completions = concurrent(
			() -> alice.writeWithToken("PATCH", "/api/learning/tasks/" + task + "/status", "{\"status\":\"COMPLETED\",\"version\":0}", null, token),
			() -> alice.writeWithToken("PATCH", "/api/learning/tasks/" + task + "/status", "{\"status\":\"COMPLETED\",\"version\":0}", null, token));
		assertThat(completions.stream().map(HttpResponse::statusCode)).containsExactlyInAnyOrder(200, 409);
		assertThat(body(alice.get("/api/learning/questions/" + question + "/answers")).get("items").size()).isEqualTo(1);
		assertThat(body(alice.get("/api/learning/tasks/" + task + "/completions")).get("items").size()).isEqualTo(1);
	}

	@Test
	void overviewCountsAllAuthorizedRecordsAndEveryFilteredPageMatchesItsDefinition() throws Exception {
		for (var index = 0; index < 105; index++) {
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,follow_up_date,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
				UUID.randomUUID().toString(), alice.id.toString(), "Synthetic count " + index, "Role", index < 100 ? "SAVED" : "OFFER",
				index < 73 ? "2026-01-01" : "2026-01-02", java.sql.Timestamp.from(NOW), java.sql.Timestamp.from(NOW));
		}
		for (var index = 0; index < 61; index++) {
			db.update("INSERT INTO learning_tasks (id,owner_id,title,status,created_at,updated_at) VALUES (?,?,?,?,?,?)",
				UUID.randomUUID().toString(), alice.id.toString(), "Synthetic task " + index, index < 58 ? "PENDING" : "CANCELLED",
				java.sql.Timestamp.from(NOW), java.sql.Timestamp.from(NOW));
		}
		create(bob, "Foreign excluded");
		createTask(bob, Map.of("title", "Foreign excluded task"));
		var result = body(alice.get("/api/overview"));
		assertThat(result.get("total_applications").asLong()).isEqualTo(105);
		assertThat(result.get("follow_ups").asLong()).isEqualTo(73);
		assertThat(result.get("open_tasks").asLong()).isEqualTo(58);
		assertThat(result.get("stages").get(0).get("count").asLong()).isEqualTo(100);
		assertThat(result.get("stages").get(3).get("count").asLong()).isEqualTo(5);
		assertThat(allIds(alice, "/api/applications?follow_up_by=2026-01-01")).hasSize(73).doesNotHaveDuplicates();
		assertThat(allIds(alice, "/api/learning/tasks?status=OPEN")).hasSize(58).doesNotHaveDuplicates();
		assertThat(body(bob.get("/api/overview")).get("total_applications").asLong()).isEqualTo(1);
		assertThat(body(alice.get("/api/learning/tasks?q=Synthetic%25")).get("items").size()).isZero();
		assertStatus(alice.get("/api/learning/tasks?status=BOGUS"), 400);
		assertStatus(alice.get("/api/learning/questions?cursor=not-valid"), 400);
	}

	@Test
	void overviewUsesLocalDaysCountsCrossDayOnceAndExcludesCancelledEndedOrOutOfRangeInterviews() throws Exception {
		assertStatus(alice.write("PUT", "/api/calendar/settings", Map.of("time_zone", "Asia/Shanghai", "revision", 0), null), 200);
		var spanning = createEvent(alice, event("COURSE", "2025-12-31T15:00:00Z", "2025-12-31T17:00:00Z", "UTC"));
		createEvent(alice, event("INTERVIEW", "2026-01-01T11:00:00Z", "2026-01-01T13:00:00Z", "UTC"));
		createEvent(alice, event("EXAM", "2026-01-07T14:00:00Z", "2026-01-07T15:00:00Z", "UTC"));
		createEvent(alice, event("INTERVIEW", "2026-01-07T16:00:00Z", "2026-01-07T17:00:00Z", "UTC"));
		var cancelled = createEvent(alice, event("INTERVIEW", "2026-01-02T12:00:00Z", "2026-01-02T13:00:00Z", "UTC"));
		assertStatus(alice.write("POST", "/api/calendar/events/" + cancelled + "/cancel", Map.of("version", 0), null), 200);
		var result = body(alice.get("/api/overview"));
		assertThat(result.get("date").asString()).isEqualTo("2026-01-01");
		assertThat(result.get("today_start").asString()).isEqualTo("2025-12-31T16:00:00Z");
		assertThat(result.get("today_events").asLong()).isEqualTo(2);
		assertThat(result.get("upcoming_interviews").asLong()).isEqualTo(2);
		var today = "/api/calendar/events?from=" + encode(result.get("today_start").asString()) + "&to=" + encode(result.get("today_end").asString()) + "&limit=1";
		assertThat(allIds(alice, today)).hasSize(2).contains(spanning);
		var upcoming = "/api/calendar/events?from=" + encode(result.get("generated_at").asString()) + "&to=" + encode(result.get("upcoming_end").asString()) + "&interviews_only=true";
		assertThat(allIds(alice, upcoming)).hasSize(2).doesNotContain(spanning, cancelled);
		assertThat(allIds(bob, upcoming)).isEmpty();
	}

	@Test
	void observabilityMetricsStayLocalAndRequestIdsMatchSanitizedErrors() throws Exception {
		var rejected = alice.get("/api/learning/tasks?status=invalid-private-filter");
		assertStatus(rejected, 400);
		assertThat(body(rejected).get("request_id").asString()).isEqualTo(rejected.headers().firstValue("X-Request-Id").orElseThrow());
		assertThat(rejected.body()).doesNotContain("invalid-private-filter", "SQL", "password");
		for (var path : List.of("/api/metrics", "/api/env", "/api/logfile", "/api/configprops", "/actuator/metrics")) {
			assertThat(alice.get(path).statusCode()).isIn(403, 404);
		}
		var server = java.lang.management.ManagementFactory.getPlatformMBeanServer();
		var beans = server.queryNames(new javax.management.ObjectName("org.springframework.boot:type=Endpoint,name=Metrics,*"), null);
		assertThat(beans).isNotEmpty();
		var measured = false;
		for (var bean : beans) {
			var names = String.valueOf(server.invoke(bean, "listNames", new Object[0], new String[0]));
			if (names.contains("offerflow.http.requests")) measured = true;
		}
		assertThat(measured).isTrue();
	}

	private String createQuestion(Client client, String application) throws Exception {
		var input = new java.util.HashMap<String, Object>(Map.of("question", "Synthetic question", "original_answer", ""));
		if (application != null) input.put("application_id", application);
		var response = client.write("POST", "/api/learning/questions", input, UUID.randomUUID().toString());
		assertStatus(response, 201);
		return body(response).get("id").asString();
	}

	private String createTask(Client client, Map<String, Object> input) throws Exception {
		var response = client.write("POST", "/api/learning/tasks", input, UUID.randomUUID().toString());
		assertStatus(response, 201);
		return body(response).get("id").asString();
	}

	private List<String> allIds(Client client, String path) throws Exception {
		var ids = new ArrayList<String>();
		String cursor = null;
		var pages = 0;
		do {
			var response = client.get(path + (cursor == null ? "" : "&cursor=" + encode(cursor)));
			assertStatus(response, 200);
			var page = body(response);
			for (var item : page.get("items")) ids.add(item.get("id").asString());
			cursor = page.get("next_cursor").isNull() ? null : page.get("next_cursor").asString();
			assertThat(++pages).isLessThan(20);
		} while (cursor != null);
		return ids;
	}

	private Map<String, Object> event(String kind, String start, String end, String zone) {
		return new java.util.HashMap<>(Map.of("title", "Synthetic calendar event", "kind", kind, "starts_at", start, "ends_at", end, "time_zone", zone));
	}
	private Map<String, Object> window(String start, String end) {
		return Map.of("title", "Synthetic preparation window", "starts_at", start, "ends_at", end, "time_zone", "UTC");
	}
	private String createEvent(Client client, Map<String, Object> input) throws Exception {
		var response = client.write("POST", "/api/calendar/events", input, UUID.randomUUID().toString());
		assertStatus(response, 201);
		return body(response).get("id").asString();
	}
	private long calendarRevision(Client client) throws Exception {
		return body(client.get("/api/calendar/settings")).get("revision").asLong();
	}

	private Map<String, Object> input(String company) {
		return Map.of("company_name", company, "job_title", "Synthetic backend internship",
			"stage", "SAVED", "jd_content", "First synthetic JD", "resume_content", "First synthetic resume");
	}

	private String create(Client client, String company) throws Exception {
		var response = client.write("POST", "/api/applications", input(company), UUID.randomUUID().toString());
		assertStatus(response, 201);
		return body(response).get("id").asString();
	}

	private long count(String table, UUID owner) {
		if (!List.of("applications", "jd_snapshots", "resume_versions", "idempotency_records", "calendar_events", "availability_windows").contains(table)) throw new IllegalArgumentException();
		return db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id = ?", Long.class, owner.toString());
	}

	private JsonNode body(HttpResponse<String> response) { return json.readTree(response.body()); }
	private static void assertStatus(HttpResponse<String> response, int status) {
		assertThat(response.statusCode()).as("HTTP status for %s; body: %s", response.uri().getPath(), response.body()).isEqualTo(status);
	}
	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
	}
	private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

	private List<HttpResponse<String>> concurrent(java.util.concurrent.Callable<HttpResponse<String>> left,
			java.util.concurrent.Callable<HttpResponse<String>> right) throws Exception {
		var gate = new CountDownLatch(1);
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var first = executor.submit(() -> { if (!gate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Start timed out"); return left.call(); });
			var second = executor.submit(() -> { if (!gate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Start timed out"); return right.call(); });
			gate.countDown();
			return List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
		}
	}

	final class Client implements AutoCloseable {
		final UUID id = UUID.randomUUID();
		final String username = "it-" + id;
		final String password = UUID.randomUUID().toString();
		final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
		final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build();
		final String beforeLogin;
		final String beforeLoginCsrf;
		final String loginHeaders;

		Client() throws Exception {
			try {
				users.insert(new UserMapper.UserRow(id, username, passwords.encode(password), "Synthetic integration user", "UTC", NOW));
				beforeLoginCsrf = token();
				beforeLogin = sessionCookie();
				var response = login(username, password);
				assertStatus(response, 200);
				loginHeaders = String.join(";", response.headers().allValues("set-cookie"));
			} catch (Exception | AssertionError failure) {
				http.close();
				throw failure;
			}
		}

		String sessionCookie() {
			return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("OFFERFLOW_SESSION"))
				.findFirst().orElseThrow().getValue();
		}
		String token() throws IOException, InterruptedException {
			var response = get("/api/auth/csrf");
			assertStatus(response, 200);
			return body(response).get("token").asString();
		}
		HttpResponse<String> login(String username, String password) throws IOException, InterruptedException {
			return send("POST", "/api/auth/login", "username=" + encode(username) + "&password=" + encode(password),
				Map.of("Content-Type", "application/x-www-form-urlencoded", "X-CSRF-TOKEN", token()));
		}
		HttpResponse<String> get(String path) throws IOException, InterruptedException {
			return send("GET", path, null, Map.of());
		}
		HttpResponse<String> write(String method, String path, Object input, String key) throws IOException, InterruptedException {
			return writeWithToken(method, path, input == null ? null : json.writeValueAsString(input), key, token());
		}
		HttpResponse<String> writeWithToken(String method, String path, String content, String key, String token) throws IOException, InterruptedException {
			var headers = new java.util.HashMap<String, String>();
			headers.put("X-CSRF-TOKEN", token);
			if (content != null) headers.put("Content-Type", "application/json");
			if (key != null) headers.put("Idempotency-Key", key);
			return send(method, path, content, headers);
		}
		HttpResponse<String> send(String method, String path, String content, Map<String, String> headers) throws IOException, InterruptedException {
			var builder = request(path);
			headers.forEach(builder::header);
			return http.send(builder.method(method, content == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(content)).build(),
				HttpResponse.BodyHandlers.ofString());
		}
		@Override public void close() { http.close(); }
	}
}
