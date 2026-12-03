package dev.offerflow.providers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.providers.ProviderFailure.Problem;

public final class OpenAiClient implements AutoCloseable {
	private final OpenAiSettings settings;
	private final JsonMapper json;
	private final HttpClient http;

	public OpenAiClient(OpenAiSettings settings, JsonMapper json) {
		settings.validate();
		this.settings = settings; this.json = json;
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
			.followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
			.proxy(new ProxySelector() {
				@Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
				@Override public void connectFailed(URI uri, SocketAddress address, IOException failure) {
					throw new IllegalStateException("Direct provider transport cannot use a proxy");
				}
			}).build();
	}

	public JsonNode transcribe(Path file, AssetModels.Media media, ProviderCall call) throws IOException {
		settings.requireEnabled();
		if (media.format().kind() != AssetModels.Kind.AUDIO || media.bytes() > OpenAiSettings.MAX_AUDIO_BYTES
				|| Files.size(file) != media.bytes()) throw new ProviderFailure(Problem.INPUT_TOO_LARGE);
		var boundary = "offerflow-" + UUID.randomUUID();
		var prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
			+ settings.transcriptionModel() + "\r\n--" + boundary
			+ "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"source."
			+ media.format().name().toLowerCase(Locale.ROOT) + "\"\r\nContent-Type: " + media.format().contentType() + "\r\n\r\n";
		var body = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(prefix),
			HttpRequest.BodyPublishers.ofFile(file), HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
		return send("/audio/transcriptions", body, "multipart/form-data; boundary=" + boundary, call);
	}

	public JsonNode respond(ObjectNode request, ProviderCall call) {
		settings.requireEnabled();
		var count = request.deepCopy();
		count.put("model", settings.responseModel());
		count.put("truncation", "disabled");
		JsonNode tokens;
		try { tokens = post("/responses/input_tokens", count, call); }
		catch (ProviderFailure failure) { throw new ProviderFailure(failure.problem(), 0L); }
		if (!"response.input_tokens".equals(tokens.path("object").asString())
				|| !tokens.path("input_tokens").isIntegralNumber() || !tokens.path("input_tokens").canConvertToLong()
				|| tokens.path("input_tokens").longValue() < 0) throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L);
		if (tokens.path("input_tokens").longValue() > settings.maxInputTokens()) throw new ProviderFailure(Problem.INPUT_TOO_LARGE, 0L);
		var generation = count.deepCopy();
		generation.put("max_output_tokens", settings.maxOutputTokens());
		generation.put("store", false);
		generation.put("stream", false);
		generation.putArray("include").add("reasoning.encrypted_content");
		return post("/responses", generation, call);
	}

	public Long responseMicros(JsonNode response) {
		var usage = response.path("usage");
		if (usage.isMissingNode() || usage.isNull()) return null;
		var input = units(usage.path("input_tokens"), settings.maxInputTokens());
		var output = units(usage.path("output_tokens"), settings.maxOutputTokens());
		var total = units(usage.path("total_tokens"), (long) settings.maxInputTokens() + settings.maxOutputTokens());
		if (input == null || output == null || total == null || total != input + output) throw new ProviderFailure(Problem.INVALID_RESPONSE);
		var cached = usage.path("input_tokens_details").path("cached_tokens");
		if (cached.isMissingNode() || cached.isNull()) return null;
		var cachedTokens = units(cached, input);
		if (cachedTokens == null) throw new ProviderFailure(Problem.INVALID_RESPONSE);
		return settings.responseEstimate(input, output, cachedTokens);
	}

	public void completed(JsonNode response, Long charged) {
		if (!"completed".equals(response.path("status").asString())
				|| (!response.path("error").isMissingNode() && !response.path("error").isNull())
				|| (!response.path("incomplete_details").isMissingNode() && !response.path("incomplete_details").isNull())) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
		}
		if (!response.path("output").isArray() || response.path("output").isEmpty() || response.path("output").size() > 12) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
		}
		for (var item : response.path("output")) {
			if ("message".equals(item.path("type").asString())) {
				if (!"assistant".equals(item.path("role").asString()) || !"completed".equals(item.path("status").asString())
						|| !item.path("content").isArray()) throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
				for (var content : item.path("content")) if ("refusal".equals(content.path("type").asString())) {
					throw new ProviderFailure(Problem.REFUSED, charged);
				}
			}
		}
	}

	public String outputText(JsonNode response, Long charged) {
		completed(response, charged);
		String text = null;
		for (var item : response.path("output")) {
			if ("reasoning".equals(item.path("type").asString())) continue;
			if (!"message".equals(item.path("type").asString())) throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
			for (var content : item.path("content")) {
				if (text != null || !"output_text".equals(content.path("type").asString()) || !content.path("text").isTextual()) {
					throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
				}
				text = content.path("text").asString();
			}
		}
		if (text == null || text.isBlank() || text.length() > 20_000) throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
		return text;
	}

	private JsonNode post(String path, ObjectNode body, ProviderCall call) {
		var bytes = json.writeValueAsBytes(body);
		if (bytes.length > OpenAiSettings.MAX_REQUEST_BYTES) throw new ProviderFailure(Problem.INPUT_TOO_LARGE, 0L);
		return send(path, HttpRequest.BodyPublishers.ofByteArray(bytes), "application/json", call);
	}

	private JsonNode send(String path, HttpRequest.BodyPublisher body, String contentType, ProviderCall call) {
		HttpRequest request;
		try {
			call.check();
			if (body.contentLength() < 0 || body.contentLength() > OpenAiSettings.MAX_REQUEST_BYTES) throw new ProviderFailure(Problem.INPUT_TOO_LARGE);
			request = HttpRequest.newBuilder(URI.create(settings.endpoint() + path))
				.timeout(Duration.ofMillis(call.remainingMillis())).header("Authorization", "Bearer " + settings.apiKey())
				.header("Content-Type", contentType).header("Accept", "application/json").POST(body).build();
		} catch (ProviderFailure notSent) { throw new ProviderFailure(notSent.problem(), 0L); }
		if (!"/responses/input_tokens".equals(path)) call.beginBillableRequest();
		var future = http.sendAsync(request, info -> new LimitedBody());
		try {
			while (true) {
				call.check();
				HttpResponse<byte[]> response;
				try { response = future.get(Math.min(250, call.remainingMillis()), TimeUnit.MILLISECONDS); }
				catch (TimeoutException pending) { continue; }
				call.check();
				if (response.statusCode() == 429) throw new ProviderFailure(Problem.RATE_LIMITED);
				if (response.statusCode() >= 500) throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN);
				if (response.statusCode() != 200) throw new ProviderFailure(Problem.REJECTED);
				if (!response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT).startsWith("application/json")) {
					throw new ProviderFailure(Problem.INVALID_RESPONSE);
				}
				try {
					var result = json.readTree(response.body());
					if (result == null || !result.isObject()) throw new ProviderFailure(Problem.INVALID_RESPONSE);
					return result;
				} catch (JacksonException invalid) { throw new ProviderFailure(Problem.INVALID_RESPONSE); }
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN);
		} catch (ExecutionException failed) {
			if (failed.getCause() instanceof ProviderFailure provider) throw provider;
			throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN);
		} finally {
			if (!future.isDone()) future.cancel(true);
		}
	}

	private static Long units(JsonNode value, long maximum) {
		return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 && value.longValue() <= maximum
			? value.longValue() : null;
	}

	private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
		private final CompletableFuture<byte[]> result = new CompletableFuture<>();
		private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		private Flow.Subscription subscription;
		@Override public CompletionStage<byte[]> getBody() { return result; }
		@Override public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
		@Override public void onNext(List<ByteBuffer> buffers) {
			for (var buffer : buffers) {
				if (buffer.remaining() > OpenAiSettings.MAX_RESPONSE_BYTES - bytes.size()) {
					subscription.cancel(); result.completeExceptionally(new ProviderFailure(Problem.INVALID_RESPONSE)); return;
				}
				var value = new byte[buffer.remaining()];
				buffer.get(value); bytes.writeBytes(value);
			}
			subscription.request(1);
		}
		@Override public void onError(Throwable error) { result.completeExceptionally(error); }
		@Override public void onComplete() { result.complete(bytes.toByteArray()); }
	}
	@Override public void close() { http.close(); }
}
