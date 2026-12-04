package dev.offerflow.providers;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.providers.DmxApiSettings.Channel;
import dev.offerflow.providers.ProviderFailure.Problem;

public final class DmxApiClient implements AutoCloseable {
	private final DmxApiSettings settings;
	private final JsonMapper json;
	private final ProviderHttp http;
	private final DmxApiCredentials credentials;

	DmxApiClient(DmxApiSettings settings, JsonMapper json, DmxApiCredentials credentials) {
		settings.validate();
		this.settings = settings; this.json = json; this.credentials = credentials;
		this.http = new ProviderHttp(settings.endpoint(), json);
	}

	public JsonNode chat(ObjectNode request, ProviderCall call) {
		settings.requireReady(Channel.REVIEW);
		var body = request.deepCopy();
		body.put("model", settings.reviewModel()).put("max_tokens", settings.maxOutputTokens()).put("stream", false);
		var bytes = json.writeValueAsBytes(body);
		if (bytes.length > OpenAiSettings.MAX_REQUEST_BYTES) throw new ProviderFailure(Problem.INPUT_TOO_LARGE, 0L);
		return http.send("/chat/completions", HttpRequest.BodyPublishers.ofByteArray(bytes), "application/json",
			() -> credentials.authorization(Channel.REVIEW, call), call, true);
	}

	public JsonNode transcribe(Path file, AssetModels.Media media, ProviderCall call) throws IOException {
		settings.requireReady(Channel.AUDIO);
		settings.parseQuote(json, media);
		if (Files.size(file) != media.bytes()) throw new ProviderFailure(Problem.SOURCE_UNAVAILABLE, 0L);
		var boundary = "offerflow-" + UUID.randomUUID();
		var prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n"
			+ settings.audioModel() + "\r\n--" + boundary
			+ "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"source."
			+ media.format().name().toLowerCase(Locale.ROOT) + "\"\r\nContent-Type: " + media.format().contentType() + "\r\n\r\n";
		var body = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(prefix),
			HttpRequest.BodyPublishers.ofFile(file), HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
		return http.send("/audio/transcriptions", body, "multipart/form-data; boundary=" + boundary,
			() -> credentials.authorization(Channel.AUDIO, call), call, true);
	}

	public Long responseMicros(JsonNode response) {
		var usage = response.path("usage");
		if (usage.isMissingNode() || usage.isNull()) return null;
		var input = units(usage.path("prompt_tokens"), settings.fixtureMaxInputTokens());
		var output = units(usage.path("completion_tokens"), settings.maxOutputTokens());
		var total = units(usage.path("total_tokens"), (long) settings.fixtureMaxInputTokens() + settings.maxOutputTokens());
		if (input == null || output == null || total == null || total < input + output) throw new ProviderFailure(Problem.INVALID_RESPONSE);
		if (total != input + output) return null;
		var cached = usage.path("prompt_tokens_details").path("cached_tokens");
		if (cached.isMissingNode() || cached.isNull()) return null;
		var cachedTokens = units(cached, input);
		if (cachedTokens == null) throw new ProviderFailure(Problem.INVALID_RESPONSE);
		return settings.responseEstimate(input, output, cachedTokens);
	}

	public String outputText(JsonNode response, Long charged) {
		if (!response.path("error").isMissingNode() && !response.path("error").isNull()
				|| !"chat.completion".equals(response.path("object").asString())
				|| !settings.reviewModel().equals(response.path("model").asString())
				|| !response.path("id").isTextual() || response.path("id").asString().isBlank()
				|| response.path("id").asString().length() > 200
				|| !response.path("choices").isArray() || response.path("choices").size() != 1) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
		}
		var choice = response.path("choices").get(0);
		var message = choice.path("message");
		if (!"assistant".equals(message.path("role").asString())
				|| !message.path("tool_calls").isMissingNode() && !message.path("tool_calls").isNull()
				|| !message.path("function_call").isMissingNode() && !message.path("function_call").isNull()
				|| !message.path("refusal").isMissingNode() && !message.path("refusal").isNull() && !message.path("refusal").isTextual()) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
		}
		if (message.path("refusal").isTextual() && !message.path("refusal").asString().isBlank()) {
			throw new ProviderFailure(Problem.REFUSED, charged);
		}
		if (!"stop".equals(choice.path("finish_reason").asString()) || !message.path("content").isTextual()
				|| message.path("content").asString().isBlank() || message.path("content").asString().length() > 20_000) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
		}
		return message.path("content").asString();
	}

	private static Long units(JsonNode value, long maximum) {
		return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 && value.longValue() <= maximum
			? value.longValue() : null;
	}
	@Override public void close() { http.close(); }
}
