package dev.offerflow.auth;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import dev.offerflow.common.ApiErrors;
import dev.offerflow.common.RequestIds;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(classes = LoginRateLimitHttpTest.TestApplication.class,
	webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"server.address=127.0.0.1", "server.servlet.session.cookie.secure=false", "spring.jmx.enabled=false",
		"offerflow.auth.login-rate-limit.max-attempts=3", "offerflow.auth.login-rate-limit.window=1m",
		"offerflow.auth.login-rate-limit.max-sources=16"
	})
@ActiveProfiles("auth-http")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LoginRateLimitHttpTest {
	@Value("${local.server.port}") int port;
	@Autowired UserMapper users;
	@Autowired JsonMapper json;
	@Autowired WriteProbe writes;
	@MockitoSpyBean PasswordEncoder passwords;
	UserMapper.UserRow alice;
	UserMapper.UserRow bob;
	String password;

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
	@Import({SecurityConfiguration.class, AuthController.class, ApiErrors.class, ApiErrors.Writer.class,
		RequestIds.class, WriteProbe.class})
	static class TestApplication {
		@Bean UserMapper users() { return mock(UserMapper.class); }
	}

	@RestController
	static class WriteProbe {
		final AtomicInteger count = new AtomicInteger();

		@PostMapping("/api/auth/write-probe")
		UserPrincipal.UserView write(Authentication authentication) {
			var user = UserPrincipal.require(authentication);
			count.incrementAndGet();
			return user.view();
		}
	}

	@BeforeEach
	void syntheticAccounts() {
		password = "synthetic-" + UUID.randomUUID();
		var hash = passwords.encode(password);
		alice = account(hash);
		bob = account(hash);
	}

	private UserMapper.UserRow account(String hash) {
		var row = new UserMapper.UserRow(UUID.randomUUID(), "auth-" + UUID.randomUUID(), hash, "Synthetic account", "UTC", Instant.EPOCH);
		when(users.findByUsername(row.username())).thenReturn(row);
		when(users.view(row.id())).thenReturn(new UserPrincipal(row).view());
		return row;
	}

	@Test
	void exactThresholdCountsSuccessAndFailureAndIgnoresSpoofedHeadersAndNewSessions() throws Exception {
		try (var client = new Client()) {
			assertStatus(client.login(alice.username(), password, Map.of()), 200);
			assertCredentialsError(client.login(alice.username(), "incorrect", Map.of()));
			assertCredentialsError(client.login("absent-" + UUID.randomUUID(), "incorrect", Map.of()));
			assertLimited(client.login(bob.username(), password, forwarded("198.51.100.10")));
			for (var address : List.of("203.0.113.8", "192.0.2.9", "127.0.0.2")) {
				try (var fresh = new Client()) {
					assertLimited(fresh.login("another-" + UUID.randomUUID(), "incorrect", forwarded(address)));
				}
			}
			verify(users, times(3)).findByUsername(anyString());
			verify(passwords, times(3)).matches(any(), anyString());
		}
	}

	@Test
	void concurrentHttpAttemptsCannotExceedTheConfiguredAdmissionCount() throws Exception {
		var clients = new ArrayList<Client>();
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (var i = 0; i < 12; i++) clients.add(new Client());
			var ready = new CountDownLatch(clients.size());
			var start = new CountDownLatch(1);
			var pending = clients.stream().map(client -> executor.submit(() -> {
				ready.countDown();
				assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
				return client.loginWithToken(alice.username(), "incorrect", client.initialToken, Map.of());
			})).toList();
			assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			var statuses = new ArrayList<Integer>();
			for (var future : pending) {
				var response = future.get(30, TimeUnit.SECONDS);
				statuses.add(response.statusCode());
				if (response.statusCode() == 429) assertLimited(response);
				else assertCredentialsError(response);
			}
			System.out.println("AUTH-019 concurrent HTTP statuses: " + statuses);
			assertThat(statuses.stream().filter(status -> status == 401).count()).isEqualTo(3);
			assertThat(statuses.stream().filter(status -> status == 429).count()).isEqualTo(9);
			verify(users, times(3)).findByUsername(alice.username());
			verify(passwords, times(3)).matches(any(), anyString());
		} finally {
			clients.forEach(Client::close);
		}
	}

	@Test
	void unknownMalformedAndWrongCredentialsHaveTheSameErrorBeforeTheLimit() throws Exception {
		try (var client = new Client()) {
			var wrong = client.login(alice.username(), "incorrect", Map.of());
			var missing = client.login("absent-" + UUID.randomUUID(), "incorrect", Map.of());
			var malformed = client.login("invalid account!", "incorrect", Map.of());
			for (var response : List.of(wrong, missing, malformed)) assertCredentialsError(response);
			assertThat(body(wrong).get("message")).isEqualTo(body(missing).get("message")).isEqualTo(body(malformed).get("message"));
			assertLimited(client.login(alice.username(), password, Map.of()));
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"ascii", "utf8"})
	void oversizedPasswordsRemainUniformAndConsumeAdmissionWithoutBcrypt(String encoding) throws Exception {
		var oversized = encoding.equals("ascii") ? "x".repeat(73) : "\u4e2d".repeat(25);
		try (var client = new Client()) {
			for (var i = 0; i < 3; i++) assertCredentialsError(client.login(alice.username(), oversized, Map.of()));
			assertLimited(client.login(alice.username(), password, Map.of()));
			verify(users, never()).findByUsername(anyString());
			verify(passwords, never()).matches(any(), anyString());
		}
	}

	@Test
	void csrfFailuresDoNotSpendAdmissionAndRetainTheirErrorAfterExhaustion() throws Exception {
		try (var client = new Client()) {
			for (var i = 0; i < 4; i++) {
				var response = client.loginWithToken(alice.username(), password, "invalid-synthetic-csrf", Map.of());
				assertStatus(response, 403);
				assertThat(body(response).get("code").asString()).isEqualTo("CSRF_INVALID");
			}
			verify(users, never()).findByUsername(anyString());
			assertStatus(client.login(alice.username(), password, Map.of()), 200);
			assertCredentialsError(client.login(alice.username(), "incorrect", Map.of()));
			assertCredentialsError(client.login(alice.username(), "incorrect", Map.of()));
			assertLimited(client.login(alice.username(), password, Map.of()));
			assertStatus(client.loginWithToken(alice.username(), password, null, Map.of()), 403);
		}
	}

	@Test
	void dependencyFailuresStayRetryableAndAreAlsoBounded() throws Exception {
		when(users.findByUsername(alice.username())).thenThrow(new CannotGetJdbcConnectionException("Synthetic unavailable database"));
		try (var client = new Client()) {
			for (var i = 0; i < 3; i++) {
				var response = client.login(alice.username(), password, Map.of());
				assertStatus(response, 503);
				assertThat(body(response).get("code").asString()).isEqualTo("DEPENDENCY_UNAVAILABLE");
				assertThat(body(response).get("retryable").asBoolean()).isTrue();
				assertThat(response.body()).doesNotContain("Synthetic unavailable database", alice.username(), password);
			}
			assertLimited(client.login(alice.username(), password, Map.of()));
			verify(users, times(3)).findByUsername(alice.username());
			verify(passwords, never()).matches(any(), anyString());
		}
	}

	@Test
	void sessionsStillRotateRejectRevokedCookiesAndIsolateStaleAccountTabs() throws Exception {
		try (var client = new Client(); var replay = HttpClient.newHttpClient()) {
			assertStatus(client.send("GET", "/api/auth/me", null, Map.of()), 401);
			var anonymousCookie = client.cookie();
			var login = client.login(alice.username(), password, Map.of());
			assertStatus(login, 200);
			assertThat(client.cookie()).isNotEqualTo(anonymousCookie);
			assertThat(String.join(";", login.headers().allValues("set-cookie")).toLowerCase()).contains("httponly", "samesite=lax");
			assertRevoked(replay, anonymousCookie, client.initialToken, alice.id());
			assertStatus(client.send("POST", "/api/auth/write-probe", null, Map.of()), 403);
			assertStatus(client.write("/api/auth/write-probe", alice.id()), 200);
			assertThat(client.send("GET", "/api/auth/me", null, Map.of()).body()).doesNotContain("password", "credentials", "authorities");

			assertStatus(client.login(bob.username(), password, Map.of()), 200);
			var bobCookie = client.cookie();
			var bobToken = client.token();
			var stale = client.send("GET", "/api/auth/me", null, Map.of("X-Expected-User", alice.id().toString()));
			assertStatus(stale, 401);
			assertThat(body(stale).get("code").asString()).isEqualTo("SESSION_CHANGED");
			for (var path : List.of("/api/auth/write-probe", "/api/auth/logout")) {
				var response = client.write(path, alice.id());
				assertStatus(response, 401);
				assertThat(body(response).get("code").asString()).isEqualTo("SESSION_CHANGED");
			}
			assertThat(writes.count).hasValue(1);
			assertThat(body(client.send("GET", "/api/auth/me", null, Map.of())).get("id").asString()).isEqualTo(bob.id().toString());
			assertStatus(client.send("POST", "/api/auth/logout", null, Map.of()), 403);
			assertStatus(client.write("/api/auth/logout", bob.id()), 204);
			assertRevoked(replay, bobCookie, bobToken, bob.id());
			var expired = client.send("GET", "/api/auth/me", null, Map.of("X-Expected-User", bob.id().toString()));
			assertStatus(expired, 401);
			assertThat(body(expired).get("code").asString()).isEqualTo("UNAUTHENTICATED");

			assertStatus(client.login(alice.username(), password, Map.of()), 200);
			assertLimited(client.login(bob.username(), password, Map.of()));
			assertStatus(client.write("/api/auth/write-probe", alice.id()), 200);
			assertStatus(client.write("/api/auth/logout", alice.id()), 204);
			assertThat(writes.count).hasValue(2);
		}
	}

	private void assertRevoked(HttpClient replay, String cookie, String token, UUID owner) throws Exception {
		var read = replay.send(request("/api/auth/me").header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
		assertStatus(read, 401);
		assertThat(body(read).get("code").asString()).isEqualTo("UNAUTHENTICATED");
		var write = replay.send(request("/api/auth/write-probe").header("Cookie", cookie).header("X-CSRF-TOKEN", token)
			.POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
		assertStatus(write, 403);
		var bootstrap = replay.send(request("/api/auth/csrf").header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
		assertStatus(bootstrap, 200);
		var freshCookie = bootstrap.headers().allValues("set-cookie").stream().map(value -> value.split(";", 2)[0])
			.filter(value -> value.startsWith("OFFERFLOW_SESSION=")).findFirst().orElseThrow();
		assertThat(freshCookie).isNotEqualTo(cookie);
		var denied = replay.send(request("/api/auth/write-probe").header("Cookie", freshCookie)
			.header("X-CSRF-TOKEN", body(bootstrap).get("token").asString()).header("X-Expected-User", owner.toString())
			.POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
		assertStatus(denied, 401);
		assertThat(body(denied).get("code").asString()).isEqualTo("UNAUTHENTICATED");
	}

	private static Map<String, String> forwarded(String address) {
		return Map.of("Forwarded", "for=\"" + address + "\";proto=https;host=untrusted.invalid",
			"X-Forwarded-For", address + ", 127.0.0.1", "X-Real-IP", address, "X-Forwarded-Proto", "https",
			"X-Forwarded-Host", "untrusted.invalid", "X-Forwarded-Port", "443");
	}

	private void assertCredentialsError(HttpResponse<String> response) {
		assertStatus(response, 401);
		assertThat(body(response).get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
		assertThat(body(response).get("retryable").asBoolean()).isFalse();
		assertThat(response.body()).doesNotContain(alice.username(), bob.username(), password, "incorrect");
	}

	private void assertLimited(HttpResponse<String> response) {
		assertStatus(response, 429);
		var error = body(response);
		assertThat(error.get("code").asString()).isEqualTo("LOGIN_RATE_LIMITED");
		assertThat(error.get("retryable").asBoolean()).isTrue();
		assertThat(error.get("details").isEmpty()).isTrue();
		assertThat(UUID.fromString(error.get("request_id").asString()).toString()).isEqualTo(error.get("request_id").asString());
		assertThat(response.headers().firstValue("X-Request-Id")).contains(error.get("request_id").asString());
		assertThat(Long.parseLong(response.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 60L);
		assertThat(response.body()).doesNotContain(alice.username(), bob.username(), password, "password_hash");
	}

	private JsonNode body(HttpResponse<String> response) { return json.readTree(response.body()); }

	private static void assertStatus(HttpResponse<String> response, int status) {
		assertThat(response.statusCode()).as("HTTP status for %s", response.uri().getPath()).isEqualTo(status);
	}

	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
	}

	final class Client implements AutoCloseable {
		final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
		final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build();
		final String initialToken;

		Client() throws Exception { initialToken = token(); }

		String token() throws Exception {
			var response = send("GET", "/api/auth/csrf", null, Map.of());
			assertStatus(response, 200);
			return body(response).get("token").asString();
		}

		String cookie() {
			return cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("OFFERFLOW_SESSION"))
				.map(cookie -> cookie.getName() + "=" + cookie.getValue()).findFirst().orElseThrow();
		}

		HttpResponse<String> login(String username, String password, Map<String, String> headers) throws Exception {
			return loginWithToken(username, password, token(), headers);
		}

		HttpResponse<String> loginWithToken(String username, String password, String token, Map<String, String> headers) throws Exception {
			var all = new java.util.HashMap<>(headers);
			all.put("Content-Type", "application/x-www-form-urlencoded");
			if (token != null) all.put("X-CSRF-TOKEN", token);
			return send("POST", "/api/auth/login", "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
				+ "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8), all);
		}

		HttpResponse<String> write(String path, UUID expected) throws Exception {
			return send("POST", path, null, Map.of("X-CSRF-TOKEN", token(), "X-Expected-User", expected.toString()));
		}

		HttpResponse<String> send(String method, String path, String content, Map<String, String> headers) throws Exception {
			var builder = request(path).method(method, content == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(content));
			headers.forEach(builder::header);
			return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
		}

		@Override public void close() { http.close(); }
	}
}
