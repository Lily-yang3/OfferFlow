package dev.offerflow.providers;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

/** Owned loopback protocol receipts, not an external provider or recognition-quality oracle. */
public final class OpenAiFixture implements AutoCloseable {
	public static final JsonMapper JSON = JsonMapper.builder().propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
	public record Request(String path, String contentType, byte[] body, @com.fasterxml.jackson.annotation.JsonIgnore String authorization) {
		public JsonNode json() { return JSON.readTree(body); }
	}
	public record Reply(int status, String contentType, byte[] body, long delayMillis, String location) {
		public Reply(int status, String contentType, byte[] body, long delayMillis) { this(status, contentType, body, delayMillis, null); }
		public static Reply json(Object value) { return new Reply(200, "application/json", JSON.writeValueAsBytes(value), 0); }
		public Reply delayed(long millis) { return new Reply(status, contentType, body, millis, location); }
		public Reply status(int code) { return new Reply(code, contentType, body, delayMillis, location); }
		public Reply redirect(URI target) { return new Reply(307, contentType, body, delayMillis, target.toString()); }
	}
	@FunctionalInterface public interface Responder { Reply reply(Request request) throws Exception; }
	private final HttpServer server;
	private final ExecutorService executor = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("protocol-fixture-", 0).factory());
	private final List<Request> requests = new CopyOnWriteArrayList<>();
	private final List<Throwable> failures = new CopyOnWriteArrayList<>();
	private final List<String> disconnects = new CopyOnWriteArrayList<>();
	private volatile Responder responder = request -> request.path().equals("/v1/responses/input_tokens")
		? count(10) : text("{\"text\":\"Synthetic protocol text\",\"unrecognized\":false}", 0L);
	private volatile boolean closing;

	public OpenAiFixture() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		server.setExecutor(executor);
		server.createContext("/v1/", exchange -> {
			try (exchange) {
				var body = exchange.getRequestBody().readNBytes(OpenAiSettings.MAX_REQUEST_BYTES + 1);
				if (body.length > OpenAiSettings.MAX_REQUEST_BYTES) throw new IllegalStateException("Fixture request exceeded production bound");
				var request = new Request(exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("Content-Type"), body,
					exchange.getRequestHeaders().getFirst("Authorization"));
				requests.add(request);
				var reply = responder.reply(request);
				if (reply.delayMillis() > 0) Thread.sleep(reply.delayMillis());
				exchange.getResponseHeaders().set("Content-Type", reply.contentType());
				if (reply.location() != null) exchange.getResponseHeaders().set("Location", reply.location());
				try {
					exchange.sendResponseHeaders(reply.status(), reply.body().length);
					exchange.getResponseBody().write(reply.body());
				} catch (IOException cancelledClient) { disconnects.add(request.path()); }
			} catch (InterruptedException stopped) {
				Thread.currentThread().interrupt();
				if (!closing) failures.add(stopped);
			} catch (Exception | AssertionError failure) { failures.add(failure); }
		});
		server.start();
	}
	public URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"); }
	public void respond(Responder next) { responder = Objects.requireNonNull(next); }
	public List<Request> requests() { return List.copyOf(requests); }
	public long count(String path) { return requests.stream().filter(request -> request.path().equals("/v1" + path)).count(); }
	public void reset() { requests.clear(); disconnects.clear(); }
	public void assertHealthy() { assertThat(failures).as("loopback fixture errors").isEmpty(); }
	public OpenAiSettings settings() { return settings(500_000L); }
	public OpenAiSettings settings(Long cachedRate) {
		return new OpenAiSettings(OpenAiSettings.Mode.LOOPBACK, endpoint(), "loopback-fixture-key", "gpt-transcribe",
			"synthetic-responses-model", "SYNTHETIC_USD_RATES_NOT_A_PROVIDER_PRICE", 6000L, 2_000_000L, cachedRate, 8_000_000L,
			16384, 2048, 1_000_000L, 20_000_000L, 100_000_000L, false, null, null);
	}
	public DmxApiSettings dmxSettings() {
		return new DmxApiSettings(OpenAiSettings.Mode.LOOPBACK, endpoint(), true, true, "synthetic-chat-model", "synthetic-audio-model",
			3_000_000L, 1_000_000L, 9_000_000L, 16384, 2048, 12345L, 1_000_000L, 20_000_000L, 100_000_000L, false,
			DmxApiSettings.CredentialSource.KEYCHAIN, false, null, null, 0);
	}
	public DmxApiSettings externalDmxSettings() {
		return new DmxApiSettings(OpenAiSettings.Mode.EXTERNAL, URI.create("https://www.dmxapi.cn/v1"),
			true, true, "qwen-plus", "unapproved-audio-model", 0, null, 0, 16384, 2048, 0,
			3_000_000, 3_000_000, 3_000_000, false, DmxApiSettings.CredentialSource.ENV,
			true, "SYNTHETIC_OFFLINE_CONTRACT_NOT_EXECUTION_PERMISSION", DmxApiSettings.TEXT_CONTRACT, 300_000);
	}
	public DmxApiClient externalDmxClient(DmxApiSettings settings) {
		return new DmxApiClient(settings, JSON, new DmxApiCredentials(settings,
			new KeychainCredential(() -> { throw new AssertionError("Synthetic fixture must not access Keychain"); }),
			() -> "synthetic-external-contract-token"),
			new ProviderHttp(endpoint(), JSON));
	}
	public static Reply qwenChat(String content) {
		var response = (tools.jackson.databind.node.ObjectNode) body(chat(content, 0L));
		response.put("model", "qwen-plus");
		((tools.jackson.databind.node.ObjectNode) response.path("choices").get(0)).put("index", 0);
		var usage = (tools.jackson.databind.node.ObjectNode) response.path("usage");
		usage.put("input_tokens", 0).put("output_tokens", 0).put("claude_cache_creation_5_m_tokens", 0)
			.put("claude_cache_creation_1_h_tokens", 0).putNull("input_tokens_details")
			.put("cost", "UNVERIFIED_COST_synthetic-external-contract-token_DO_NOT_RETAIN");
		for (var details : List.of((tools.jackson.databind.node.ObjectNode) usage.path("prompt_tokens_details"),
				usage.putObject("completion_tokens_details").put("reasoning_tokens", 0))) {
			details.put("text_tokens", 0).put("audio_tokens", 0).put("image_tokens", 0);
		}
		return Reply.json(response);
	}
	public static Reply count(long tokens) { return Reply.json(Map.of("object", "response.input_tokens", "input_tokens", tokens)); }
	public static Reply text(String text, Long cached) {
		var response = JSON.createObjectNode().put("status", "completed");
		var details = response.putObject("usage").put("input_tokens", 10).put("output_tokens", 5).put("total_tokens", 15)
			.putObject("input_tokens_details");
		if (cached != null) details.put("cached_tokens", cached);
		response.putArray("output").addObject().put("type", "message").put("role", "assistant").put("status", "completed")
			.putArray("content").addObject().put("type", "output_text").put("text", text);
		return Reply.json(response);
	}
	public static Reply chat(String content, Long cached) {
		var response = JSON.createObjectNode().put("object", "chat.completion").put("model", "synthetic-chat-model").put("id", "synthetic-completion");
		var details = response.putObject("usage").put("prompt_tokens", 10).put("completion_tokens", 5).put("total_tokens", 15)
			.putObject("prompt_tokens_details");
		if (cached != null) details.put("cached_tokens", cached);
		response.putArray("choices").addObject().put("finish_reason", "stop")
			.putObject("message").put("role", "assistant").put("content", content);
		return Reply.json(response);
	}
	public static JsonNode body(Reply reply) { return JSON.readTree(reply.body()); }
	@Override public void close() throws Exception {
		closing = true;
		server.stop(0);
		executor.shutdownNow();
		assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).as("owned protocol handlers exited").isTrue();
		assertHealthy();
	}
}
