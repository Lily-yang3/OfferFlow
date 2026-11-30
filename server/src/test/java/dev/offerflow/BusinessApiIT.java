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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.auth.UserMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("integration")
@Import(BusinessApiIT.FixedTime.class)
class BusinessApiIT {
	static final Instant NOW = Instant.parse("2026-01-01T12:00:00.123456Z");
	@Value("${local.server.port}") int port;
	@Autowired UserMapper users;
	@Autowired PasswordEncoder passwords;
	@Autowired JsonMapper json;
	@Autowired JdbcTemplate db;
	@MockitoSpyBean ApplicationMapper applications;
	Client alice;
	Client bob;

	@TestConfiguration
	static class FixedTime {
		@Bean @Primary Clock testClock() { return Clock.fixed(NOW, ZoneOffset.UTC); }
	}

	@BeforeEach
	void accounts() throws Exception {
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("offerflow_test");
		alice = new Client();
		bob = new Client();
	}

	@AfterEach
	void closeClients() {
		if (alice != null) alice.close();
		if (bob != null) bob.close();
	}

	@Test
	void sessionRotatesProtectsWritesAndIsInvalidAfterLogout() throws Exception {
		try (var anonymous = HttpClient.newHttpClient()) {
			var response = anonymous.send(request("/api/applications").GET().build(), HttpResponse.BodyHandlers.ofString());
			assertStatus(response, 401);
			assertThat(body(response).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		}
		assertThat(alice.beforeLogin).isNotEqualTo(alice.sessionCookie());
		assertThat(alice.loginHeaders.toLowerCase()).contains("httponly", "samesite=lax");
		assertThat(alice.get("/api/auth/me").body()).doesNotContain("password", "credentials", "authorities");
		var denied = alice.send("POST", "/api/applications", json.writeValueAsString(input("CSRF probe")), Map.of(
			"Content-Type", "application/json", "Idempotency-Key", UUID.randomUUID().toString()));
		assertStatus(denied, 403);
		assertThat(body(denied).get("code").asString()).isEqualTo("CSRF_INVALID");
		assertThat(count("applications", alice.id)).isZero();
		assertStatus(alice.write("POST", "/api/auth/logout", null, null), 204);
		assertStatus(alice.get("/api/auth/me"), 401);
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
		if (!List.of("applications", "jd_snapshots", "resume_versions", "idempotency_records").contains(table)) throw new IllegalArgumentException();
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
		final String loginHeaders;

		Client() throws Exception {
			try {
				users.insert(new UserMapper.UserRow(id, username, passwords.encode(password), "Synthetic integration user", "UTC", NOW));
				token();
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
