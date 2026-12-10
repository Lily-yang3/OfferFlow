package dev.offerflow.providers;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.common.AppException;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.parsing.UsageModels;
import dev.offerflow.providers.ProviderFailure.Problem;

@Component
public final class LocalAsrProvider {
	private static final Logger log = LoggerFactory.getLogger(LocalAsrProvider.class);
	private final LocalAsrSettings settings;
	private final OriginalInputs originals;
	private final JsonMapper json;
	private final LocalAsrProcess process;
	private final String unavailable;

	@org.springframework.beans.factory.annotation.Autowired
	public LocalAsrProvider(LocalAsrSettings settings, OriginalInputs originals, JsonMapper json) {
		this(settings, originals, json, new LocalAsrProcess(), System.getProperty("os.name", "").startsWith("Mac"));
	}
	LocalAsrProvider(LocalAsrSettings settings, OriginalInputs originals, JsonMapper json, LocalAsrProcess process, boolean mac) {
		this.settings = settings; this.originals = originals; this.json = json; this.process = process;
		this.unavailable = probe(mac);
		if (settings.enabled() && unavailable != null) log.atWarn().addKeyValue("event", "local_asr_unavailable")
			.addKeyValue("reason", unavailable).log("Native ASR remains unavailable; no cloud fallback or asset installation");
	}
	private String probe(boolean mac) {
		if (!settings.enabled()) return "DISABLED";
		if (!mac) return "UNSUPPORTED_PLATFORM";
		if (!settings.executableBound()) return "EXECUTABLE_UNAVAILABLE";
		try {
			var reply = read(process.invoke(settings.executable(), List.of("probe"), new ProviderCall(6000, () -> {})));
			exact(reply, Set.of("schema_version", "operation", "locale", "installed"));
			if (!LocalAsrSettings.CONTRACT.equals(reply.path("schema_version").asString())
					|| !"probe".equals(reply.path("operation").asString())
					|| !LocalAsrSettings.LOCALE.equals(reply.path("locale").asString()) || !reply.path("installed").isBoolean()) {
				return "PROBE_FAILED";
			}
			return reply.path("installed").asBoolean() ? null : "ASSETS_UNAVAILABLE";
		} catch (ProviderFailure unavailable) { return "PROBE_FAILED"; }
	}
	public boolean ready() { return unavailable == null && settings.executableBound(); }
	public LocalAsrSettings.Capability capability() {
		var reason = unavailable != null ? unavailable : settings.executableBound() ? null : "EXECUTABLE_UNAVAILABLE";
		return new LocalAsrSettings.Capability(settings.enabled(), reason == null, LocalAsrSettings.VERSION,
			"Apple SpeechTranscriber (macOS, installed zh_CN)", LocalAsrSettings.LOCALE, LocalAsrSettings.CURRENCY,
			reason == null ? settings.policyId(json) : null, reason);
	}
	public void requireConsent(String policyId) {
		if (!ready()) throw new AppException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
			"LOCAL_ASR_DISABLED", "本机语音识别未就绪；不会下载或回退外部服务。");
		if (!settings.policyId(json).equals(policyId)) throw new AppException(org.springframework.http.HttpStatus.CONFLICT,
			"PROVIDER_POLICY_CHANGED", "本机识别器或处理边界已变化，请重新确认；旧同意不能升级为新配置。");
	}
	public UsageModels.Quote quote(AssetModels.Media media) {
		requireReady();
		if (media.format() != AssetModels.Format.WAV) throw new ProviderFailure(Problem.UNSUPPORTED_MEDIA, 0L);
		if (media.bytes() < 1 || media.bytes() > LocalAsrSettings.MAX_BYTES || media.durationMillis() == null
				|| media.durationMillis() < 1 || media.durationMillis() > LocalAsrSettings.MAX_DURATION_MILLIS) {
			throw new ProviderFailure(Problem.INPUT_TOO_LARGE, 0L);
		}
		return settings.quote(json);
	}
	public ProviderResult parse(Source source, ProviderCall call) {
		if (!LocalAsrSettings.VERSION.equals(source.row().processorVersion()) || source.row().scenario() != Scenario.SUCCESS
				|| !source.quote().equals(quote(source.media()))) throw new ProviderFailure(Problem.DISABLED, 0L);
		try (var file = originals.open(source.row().ownerId(), source.row().assetId(), source.row().sourceVersion(),
				source.media(), LocalAsrSettings.MAX_BYTES, call)) {
			requireReady(); call.check();
			var bytes = process.invoke(settings.executable(),
				List.of("transcribe", file.path().toString(), source.row().sourceSha256()), call);
			requireReady(); call.check();
			return decode(source, bytes);
		} catch (IOException unavailable) { throw new ProviderFailure(Problem.SOURCE_UNAVAILABLE, 0L); }
	}
	private ProviderResult decode(Source source, byte[] bytes) {
		var value = read(bytes);
		exact(value, Set.of("schema_version", "operation", "provider", "locale", "model_revision_exposed",
			"remote_provider_invoked", "asset_installation_requested", "microphone_used", "os_version", "input_sha256",
			"input_bytes", "input_frames", "sample_rate_hz", "input_duration_seconds", "analysis_elapsed_ms", "segments", "transcript"));
		if (!LocalAsrSettings.CONTRACT.equals(value.path("schema_version").asString())
				|| !"transcribe".equals(value.path("operation").asString())
				|| !"apple-speech-transcriber-on-device".equals(value.path("provider").asString())
				|| !LocalAsrSettings.LOCALE.equals(value.path("locale").asString())
				|| !source.row().sourceSha256().equals(value.path("input_sha256").asString())
				|| number(value, "input_bytes") != source.media().bytes()
				|| !value.path("sample_rate_hz").isNumber() || value.path("sample_rate_hz").asDouble() != 16000
				|| number(value, "input_frames") < 1) throw invalid();
		for (var field : List.of("model_revision_exposed", "remote_provider_invoked", "asset_installation_requested", "microphone_used")) {
			if (!value.path(field).isBoolean() || value.path(field).asBoolean()) throw invalid();
		}
		var duration = seconds(value, "input_duration_seconds");
		if (Math.abs(duration * 1000 - source.media().durationMillis()) > 1
				|| Math.abs(duration - number(value, "input_frames") / 16000d) > 0.000001) throw invalid();
		var elapsed = number(value, "analysis_elapsed_ms");
		if (elapsed > OpenAiSettings.CALL_MILLIS) throw invalid();
		var os = value.path("os_version");
		if (!os.isTextual() || os.asString().isBlank() || os.asString().length() > 100
				|| os.asString().codePoints().anyMatch(Character::isISOControl)) throw invalid();
		var segments = value.path("segments");
		if (!segments.isArray() || segments.isEmpty() || segments.size() > LocalAsrSettings.MAX_SEGMENTS) throw invalid();
		var utterances = new ArrayList<Utterance>();
		var texts = new ArrayList<String>();
		long previousStart = -1;
		for (var segment : segments) {
			exact(segment, Set.of("text", "start_seconds", "duration_seconds"));
			var text = segment.path("text");
			if (!text.isTextual() || text.asString().isBlank() || text.asString().length() > 1000
					|| text.asString().codePoints().anyMatch(point -> point >= 0xd800 && point <= 0xdfff
						|| Character.isISOControl(point) && point != '\n' && point != '\t')) throw invalid();
			var start = seconds(segment, "start_seconds");
			var length = seconds(segment, "duration_seconds");
			long from = Math.round(start * 1000), to = Math.round((start + length) * 1000);
			if (length <= 0 || from < previousStart || from >= to || to > source.media().durationMillis()) throw invalid();
			previousStart = from;
			utterances.add(new Utterance(from, to, text.asString(), false)); texts.add(text.asString());
		}
		var transcript = value.path("transcript");
		if (!transcript.isTextual() || transcript.asString().length() > LocalAsrSettings.MAX_TEXT
				|| !transcript.asString().equals(String.join("\n", texts))) throw invalid();
		var details = new LocalRecognition("apple-speech-transcriber-on-device", LocalAsrSettings.LOCALE, os.asString(),
			settings.executableSha256(), hash(bytes), null, elapsed);
		return new ProviderResult(0L, List.of(new AudioChunk(0, List.copyOf(utterances))), List.of(), details);
	}
	public static void validateRecognition(LocalRecognition recognition, UsageModels.Quote quote, JsonMapper json) {
		if (recognition == null || !LocalAsrSettings.CURRENCY.equals(quote.currency()) || quote.simulated()) throw invalid();
		var policy = json.readValue(quote.policyJson(), LocalAsrSettings.Policy.class);
		if (policy == null || !LocalAsrSettings.CONTRACT.equals(policy.contract())
				|| !"apple-speech-transcriber-on-device".equals(policy.engine()) || !LocalAsrSettings.LOCALE.equals(policy.locale())
				|| !"PCM_16_MONO_16000_WAV".equals(policy.inputEncoding())
				|| policy.maxBytes() != LocalAsrSettings.MAX_BYTES || policy.maxDurationMillis() != LocalAsrSettings.MAX_DURATION_MILLIS
				|| policy.maxOutputBytes() != LocalAsrProcess.MAX_OUTPUT || policy.maxTextCharacters() != LocalAsrSettings.MAX_TEXT
				|| policy.maxSegments() != LocalAsrSettings.MAX_SEGMENTS
				|| policy.deadlineMillis() != OpenAiSettings.CALL_MILLIS || !"NO_PROVIDER_CHARGE".equals(policy.supplierAccounting())
				|| policy.modelRevision() != null || policy.executableSha256() == null
				|| !policy.executableSha256().matches("[a-f0-9]{64}")
				|| !quote.priceVersion().equals("local-" + dev.offerflow.common.RequestHash.of(json, policy).substring(0, 40))
				|| !"apple-speech-transcriber-on-device".equals(recognition.engine())
				|| !LocalAsrSettings.LOCALE.equals(recognition.locale()) || recognition.modelRevision() != null
				|| !policy.executableSha256().equals(recognition.executableSha256())
				|| recognition.outputSha256() == null || !recognition.outputSha256().matches("[a-f0-9]{64}")
				|| recognition.osVersion() == null || recognition.osVersion().isBlank() || recognition.osVersion().length() > 100
				|| recognition.osVersion().codePoints().anyMatch(Character::isISOControl)
				|| recognition.analysisMillis() < 0 || recognition.analysisMillis() > OpenAiSettings.CALL_MILLIS) throw invalid();
	}
	private JsonNode read(byte[] bytes) {
		try { return json.readTree(bytes); }
		catch (JacksonException invalid) { throw invalid(); }
	}
	private static void exact(JsonNode value, Set<String> fields) {
		if (value == null || !value.isObject() || value.size() != fields.size() || fields.stream().anyMatch(field -> !value.has(field))) throw invalid();
	}
	private static long number(JsonNode node, String field) {
		var value = node.path(field);
		if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) throw invalid();
		return value.asLong();
	}
	private static double seconds(JsonNode node, String field) {
		var value = node.path(field);
		if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < 0 || value.asDouble() > 60) throw invalid();
		return value.asDouble();
	}
	private static String hash(byte[] bytes) {
		try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
		catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
	}
	private void requireReady() { if (!ready()) throw new ProviderFailure(Problem.DISABLED, 0L); }
	private static ProviderFailure invalid() { return new ProviderFailure(Problem.INVALID_RESPONSE, 0L); }
}
