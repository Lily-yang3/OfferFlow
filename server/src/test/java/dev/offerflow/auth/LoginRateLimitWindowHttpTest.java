package dev.offerflow.auth;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(classes = LoginRateLimitHttpTest.TestApplication.class,
	webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"server.address=127.0.0.1", "server.servlet.session.cookie.secure=false", "spring.jmx.enabled=false",
		"offerflow.auth.login-rate-limit.max-attempts=1", "offerflow.auth.login-rate-limit.window=1s",
		"offerflow.auth.login-rate-limit.max-sources=1"
	})
@ActiveProfiles("auth-http")
@DirtiesContext
class LoginRateLimitWindowHttpTest {
	@Value("${local.server.port}") int port;
	@Autowired JsonMapper json;
	@Autowired UserMapper users;
	@MockitoSpyBean PasswordEncoder passwords;

	@Test
	void unchangedHttpClientRecoversAfterRetryAfterWithoutResettingCookiesOrHeaders() throws Exception {
		try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build()) {
			var csrf = client.send(request("/api/auth/csrf").GET().build(), HttpResponse.BodyHandlers.ofString());
			assertThat(csrf.statusCode()).isEqualTo(200);
			var login = request("/api/auth/login").header("X-CSRF-TOKEN", json.readTree(csrf.body()).get("token").asString())
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString("username=synthetic&password=" + "x".repeat(73))).build();
			var before = client.send(login, HttpResponse.BodyHandlers.ofString());
			assertThat(before.statusCode()).isEqualTo(401);
			assertThat(json.readTree(before.body()).get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
			var blocked = client.send(login, HttpResponse.BodyHandlers.ofString());
			assertThat(blocked.statusCode()).isEqualTo(429);
			assertThat(json.readTree(blocked.body()).get("code").asString()).isEqualTo("LOGIN_RATE_LIMITED");
			var retry = Long.parseLong(blocked.headers().firstValue("Retry-After").orElseThrow());
			assertThat(retry).isEqualTo(1);
			Thread.sleep(Duration.ofSeconds(retry));
			var recovered = client.send(login, HttpResponse.BodyHandlers.ofString());
			assertThat(recovered.statusCode()).isEqualTo(401);
			assertThat(json.readTree(recovered.body()).get("code").asString()).isEqualTo("INVALID_CREDENTIALS");
			assertThat(client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(429);
			verify(users, never()).findByUsername(anyString());
			verify(passwords, never()).matches(any(), anyString());
		}
	}

	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5));
	}
}
