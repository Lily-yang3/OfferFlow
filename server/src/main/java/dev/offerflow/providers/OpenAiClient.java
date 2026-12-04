package dev.offerflow.providers;

import java.io.IOException;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.providers.ProviderFailure.Problem;

public final class OpenAiClient implements AutoCloseable {
	private final OpenAiSettings settings;
	private final JsonMapper json;
	private final ProviderHttp http;

	public OpenAiClient(OpenAiSettings settings, JsonMapper json) {
		settings.validate();
		this.settings = settings; this.json = json;
		this.http = new ProviderHttp(settings.endpoint(), json);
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
		return http.send(path, body, contentType, () -> "Bearer " + settings.apiKey(), call, !"/responses/input_tokens".equals(path));
	}

	private static Long units(JsonNode value, long maximum) {
		return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 && value.longValue() <= maximum
			? value.longValue() : null;
	}

	@Override public void close() { http.close(); }
}
