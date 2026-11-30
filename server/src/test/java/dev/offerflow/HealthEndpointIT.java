package dev.offerflow;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("integration")
class HealthEndpointIT {

	@Value("${local.server.port}")
	private int port;

	@Test
	void returnsHealthWithoutInternalDetails() throws IOException, InterruptedException {
		var response = get("/api/health");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).isEqualToIgnoringWhitespace("{\"status\":\"UP\"}");
	}

	@ParameterizedTest
	@ValueSource(strings = { "/api/env", "/api/beans", "/api", "/actuator/health" })
	void doesNotExposeOtherManagementEndpoints(String path) throws IOException, InterruptedException {
		assertThat(get(path).statusCode()).isEqualTo(401);
	}

	private HttpResponse<String> get(String path) throws IOException, InterruptedException {
		var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
			.timeout(Duration.ofSeconds(5))
			.GET()
			.build();
		try (var client = HttpClient.newHttpClient()) {
			return client.send(request, HttpResponse.BodyHandlers.ofString());
		}
	}
}
