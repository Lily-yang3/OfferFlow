package dev.offerflow.providers;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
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
		this(settings, json, credentials, null);
	}

	DmxApiClient(DmxApiSettings settings, JsonMapper json, DmxApiCredentials credentials, ProviderHttp transport) {
		settings.validate();
		this.settings = settings; this.json = json; this.credentials = credentials;
		this.http = transport == null ? new ProviderHttp(settings.endpoint(), json) : transport;
	}

	public JsonNode chat(ObjectNode request, ProviderCall call) {
		settings.requireReady(Channel.REVIEW);
		if (settings.mode() == OpenAiSettings.Mode.EXTERNAL) requireTextInput(request);
		var body = request.deepCopy();
		body.put("model", settings.reviewModel()).put("max_tokens", settings.maxOutputTokens()).put("stream", false);
		if (settings.mode() == OpenAiSettings.Mode.EXTERNAL) {
			body.put("n", 1).put("enable_thinking", false).put("enable_search", false);
			body.putObject("response_format").put("type", "json_object");
		}
		var bytes = json.writeValueAsBytes(body);
		var maximum = settings.mode() == OpenAiSettings.Mode.EXTERNAL ? DmxApiSettings.TEXT_MAX_REQUEST_BYTES : OpenAiSettings.MAX_REQUEST_BYTES;
		if (bytes.length > maximum) throw new ProviderFailure(Problem.INPUT_TOO_LARGE, 0L);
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
		if (settings.mode() == OpenAiSettings.Mode.EXTERNAL) {
			requireTextUsage(usage);
			return null;
		}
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
		if (settings.mode() == OpenAiSettings.Mode.EXTERNAL && (!Long.valueOf(0).equals(units(choice.path("index"), 0))
				|| present(response.path("search_results")) || present(message.path("search_results"))
				|| present(message.path("annotations")) || present(message.path("audio"))
				|| present(message.path("reasoning_content"))
					&& (!message.path("reasoning_content").isTextual() || !message.path("reasoning_content").asString().isEmpty()))) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, charged);
		}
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

	private static void requireTextInput(ObjectNode request) {
		var messages = request.path("messages");
		if (!request.propertyNames().equals(Set.of("messages")) || !messages.isArray() || messages.size() != 2) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L);
		}
		for (int index = 0; index < 2; index++) {
			var message = messages.get(index);
			if (!message.isObject() || !message.propertyNames().equals(Set.of("role", "content"))
					|| !(index == 0 ? "system" : "user").equals(message.path("role").asString())
					|| !message.path("content").isTextual() || message.path("content").asString().isBlank()) {
				throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L);
			}
		}
	}

	private void requireTextUsage(JsonNode usage) {
		var input = units(usage.path("prompt_tokens"), DmxApiSettings.TEXT_MAX_INPUT_TOKENS);
		var output = units(usage.path("completion_tokens"), settings.maxOutputTokens());
		var total = units(usage.path("total_tokens"), (long) DmxApiSettings.TEXT_MAX_INPUT_TOKENS + settings.maxOutputTokens());
		if (!usage.isObject() || input == null || output == null || total == null || total != input + output) {
			throw new ProviderFailure(Problem.INVALID_RESPONSE);
		}
		var primary = Set.of("prompt_tokens", "completion_tokens", "total_tokens", "prompt_tokens_details", "completion_tokens_details");
		var placeholders = Set.of("input_tokens", "output_tokens", "claude_cache_creation_5_m_tokens", "claude_cache_creation_1_h_tokens");
		for (var field : usage.propertyNames()) {
			if (primary.contains(field)) continue;
			var value = usage.path(field);
			if (placeholders.contains(field) && Long.valueOf(0).equals(units(value, 0))
					|| "input_tokens_details".equals(field) && value.isNull()
					|| "cost".equals(field) && value.isTextual()) continue;
			throw new ProviderFailure(Problem.INVALID_RESPONSE);
		}
		requireTextDetails(usage.path("prompt_tokens_details"), "cached_tokens", input);
		requireTextDetails(usage.path("completion_tokens_details"), "reasoning_tokens", 0);
	}

	private static void requireTextDetails(JsonNode details, String counter, long maximum) {
		if (!present(details)) return;
		if (!details.isObject()) throw new ProviderFailure(Problem.INVALID_RESPONSE);
		for (var field : details.propertyNames()) {
			var value = details.path(field);
			if (counter.equals(field) && (!present(value) || units(value, maximum) != null)
					|| Set.of("text_tokens", "audio_tokens", "image_tokens").contains(field)
						&& Long.valueOf(0).equals(units(value, 0))) continue;
			throw new ProviderFailure(Problem.INVALID_RESPONSE);
		}
	}

	private static boolean present(JsonNode value) { return !value.isMissingNode() && !value.isNull(); }
	private static Long units(JsonNode value, long maximum) {
		return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 && value.longValue() <= maximum
			? value.longValue() : null;
	}
	@Override public void close() { http.close(); }
}
