package dev.offerflow.providers;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.common.RequestHash;
import dev.offerflow.parsing.UsageModels;

@ConfigurationProperties("offerflow.openai")
public record OpenAiSettings(
	@DefaultValue("DISABLED") Mode mode,
	@DefaultValue("https://api.openai.com/v1") URI endpoint,
	String apiKey,
	@DefaultValue("gpt-transcribe") String transcriptionModel,
	String responseModel, String priceLabel,
	Long audioMinuteMicros, Long inputMillionMicros, Long cachedInputMillionMicros, Long outputMillionMicros,
	@DefaultValue("16384") int maxInputTokens, @DefaultValue("2048") int maxOutputTokens,
	long requestBudgetMicros, long ownerDailyBudgetMicros, long globalDailyBudgetMicros,
	boolean externalCallsApproved, String approvalReference, String dataRegion) {
	public enum Mode { DISABLED, LOOPBACK, EXTERNAL }
	public static final String PARSE_VERSION = "openai-file-v1";
	public static final String REVIEW_VERSION = "openai-review-v1";
	public static final long MAX_AUDIO_BYTES = 25_000_000;
	public static final long MAX_IMAGE_BYTES = 10_000_000;
	public static final long MAX_PDF_BYTES = 10_000_000;
	public static final int MAX_PDF_PAGES = 20;
	public static final int MAX_IMAGES = 4;
	public static final long MAX_IMAGE_TOTAL_BYTES = 20_000_000;
	public static final int MAX_REQUEST_BYTES = 30_000_000;
	public static final int MAX_RESPONSE_BYTES = 262_144;
	public static final long CALL_MILLIS = 25_000;

	public record Policy(Mode mode, String endpoint, String transcriptionModel, String responseModel,
		String priceLabel, long audioMinuteMicros, long inputMillionMicros, Long cachedInputMillionMicros, long outputMillionMicros,
		int maxInputTokens, int maxOutputTokens, UsageModels.Limits limits,
		String approvalReference, String dataRegion) {}

	public boolean enabled() { return mode != Mode.DISABLED; }

	public void validate() {
		if (mode == null) invalid("an explicit supported mode is required");
		if (!enabled()) return;
		if (endpoint == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
				|| !"/v1".equals(endpoint.getPath())) invalid("endpoint must be an explicit /v1 base without credentials, query or fragment");
		if (mode == Mode.LOOPBACK) {
			if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())
					|| endpoint.getPort() < 1024 || endpoint.getPort() > 65535) invalid("loopback mode requires a literal local IPv4 endpoint and an explicit unprivileged port");
		} else if (mode != Mode.EXTERNAL || !"https".equals(endpoint.getScheme()) || !"api.openai.com".equals(endpoint.getHost())
				|| (endpoint.getPort() != -1 && endpoint.getPort() != 443)
				|| !externalCallsApproved || !text(approvalReference, 100) || !text(dataRegion, 100)) {
			invalid("external mode requires the official HTTPS endpoint and explicit operator approval/region declarations");
		}
		if (apiKey == null || apiKey.length() < 8 || apiKey.length() > 4096
				|| apiKey.chars().anyMatch(value -> value < 0x21 || value > 0x7e)) invalid("API key is absent or invalid");
		if (!"gpt-transcribe".equals(transcriptionModel)) invalid("this adapter only supports the current duration-priced gpt-transcribe contract");
		if (responseModel == null || !responseModel.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) invalid("a Responses-capable model must be explicitly configured");
		if (!text(priceLabel, 100) || !price(audioMinuteMicros) || !price(inputMillionMicros) || !price(outputMillionMicros)) {
			invalid("dated, positive USD price inputs must be explicitly configured; no price is inferred");
		}
		if (cachedInputMillionMicros != null && (cachedInputMillionMicros < 0 || cachedInputMillionMicros > inputMillionMicros)) {
			invalid("an optional cached-input price must be nonnegative and no higher than the reserved input rate");
		}
		if (maxInputTokens < 1 || maxInputTokens > 128_000 || maxOutputTokens < 1 || maxOutputTokens > 8192) invalid("token limits are invalid");
		if (requestBudgetMicros < 1 || requestBudgetMicros > ownerDailyBudgetMicros
				|| ownerDailyBudgetMicros > globalDailyBudgetMicros || globalDailyBudgetMicros > 1_000_000_000_000L) invalid("USD budget limits are invalid");
		if (responseCost(maxInputTokens, maxOutputTokens) > requestBudgetMicros) invalid("the request budget cannot reserve one bounded response");
	}

	public Policy policy() {
		requireEnabled();
		return new Policy(mode, endpoint.toString(), transcriptionModel, responseModel, priceLabel,
			audioMinuteMicros, inputMillionMicros, cachedInputMillionMicros, outputMillionMicros, maxInputTokens, maxOutputTokens,
			new UsageModels.Limits(requestBudgetMicros, ownerDailyBudgetMicros, globalDailyBudgetMicros),
			mode == Mode.EXTERNAL ? approvalReference : "LOCAL_PROTOCOL_FIXTURE",
			mode == Mode.EXTERNAL ? dataRegion : "LOCAL_LOOPBACK");
	}

	public UsageModels.Quote quote(JsonMapper json, long maximumMicros) {
		var policy = policy();
		if (maximumMicros < 1 || maximumMicros > requestBudgetMicros) throw new ProviderFailure(ProviderFailure.Problem.BUDGET_EXCEEDED);
		var snapshot = json.writeValueAsString(policy);
		return new UsageModels.Quote("USD", "openai-" + RequestHash.of(json, policy).substring(0, 40), 1L,
			maximumMicros, policy.limits(), snapshot, mode == Mode.LOOPBACK ? "openai-loopback" : "openai");
	}
	public ProviderConsent consent(JsonMapper json) {
		return enabled() ? new ProviderConsent(mode, "openai-" + RequestHash.of(json, policy()).substring(0, 40)) : null;
	}
	public void requireConsent(ProviderConsent acknowledged, JsonMapper json) {
		if (acknowledged == null || !acknowledged.equals(consent(json))) {
			throw new dev.offerflow.common.AppException(org.springframework.http.HttpStatus.CONFLICT, "PROVIDER_POLICY_CHANGED",
				"处理模式或配置已变化，请重新核对并明确确认；不会把本机同意升级为外部调用。");
		}
	}

	public UsageModels.Quote parseQuote(JsonMapper json, AssetModels.Media media) {
		requireEnabled();
		long maximum;
		switch (media.format().kind()) {
			case AUDIO -> {
				if (media.bytes() > MAX_AUDIO_BYTES || media.durationMillis() == null || media.durationMillis() < 1
						|| media.durationMillis() > 3_600_000) throw new ProviderFailure(ProviderFailure.Problem.INPUT_TOO_LARGE);
				maximum = Math.multiplyExact(Math.ceilDiv(media.durationMillis(), 60_000), audioMinuteMicros);
			}
			case IMAGE -> {
				if (media.bytes() > MAX_IMAGE_BYTES) throw new ProviderFailure(ProviderFailure.Problem.INPUT_TOO_LARGE);
				maximum = responseCost(maxInputTokens, maxOutputTokens);
			}
			case PDF -> {
				if (media.bytes() > MAX_PDF_BYTES || media.pages() == null || media.pages() < 1 || media.pages() > MAX_PDF_PAGES) {
					throw new ProviderFailure(ProviderFailure.Problem.INPUT_TOO_LARGE);
				}
				maximum = responseCost(maxInputTokens, maxOutputTokens);
			}
			default -> throw new ProviderFailure(ProviderFailure.Problem.UNSUPPORTED_MEDIA);
		}
		return quote(json, maximum);
	}

	public UsageModels.Quote reviewQuote(JsonMapper json) {
		requireEnabled();
		return quote(json, responseCost(maxInputTokens, maxOutputTokens));
	}

	public long responseCost(long input, long output) {
		return Math.addExact(amount(BigDecimal.valueOf(input), inputMillionMicros, 1_000_000),
			amount(BigDecimal.valueOf(output), outputMillionMicros, 1_000_000));
	}

	public Long responseEstimate(long input, long output, long cached) {
		if (cached < 0 || cached > input) throw new ProviderFailure(ProviderFailure.Problem.INVALID_RESPONSE);
		if (cached > 0 && cachedInputMillionMicros == null) return null;
		var inputAmount = BigDecimal.valueOf(input - cached).multiply(BigDecimal.valueOf(inputMillionMicros));
		if (cached > 0) inputAmount = inputAmount.add(BigDecimal.valueOf(cached).multiply(BigDecimal.valueOf(cachedInputMillionMicros)));
		return Math.addExact(inputAmount.divide(BigDecimal.valueOf(1_000_000), 0, RoundingMode.CEILING).longValueExact(),
			amount(BigDecimal.valueOf(output), outputMillionMicros, 1_000_000));
	}

	public long audioCost(BigDecimal seconds) { return amount(seconds, audioMinuteMicros, 60); }

	public void requireEnabled() {
		if (!enabled()) throw new ProviderFailure(ProviderFailure.Problem.DISABLED);
	}

	private static long amount(BigDecimal units, Long price, long divisor) {
		if (units == null || units.signum() < 0 || price == null || price < 1) throw new ProviderFailure(ProviderFailure.Problem.INVALID_RESPONSE);
		return units.multiply(BigDecimal.valueOf(price)).divide(BigDecimal.valueOf(divisor), 0, RoundingMode.CEILING).longValueExact();
	}
	private static boolean price(Long value) { return value != null && value > 0 && value <= 1_000_000_000; }
	private static boolean text(String value, int max) {
		return value != null && !value.isBlank() && value.length() <= max && value.codePoints().noneMatch(Character::isISOControl);
	}
	private static void invalid(String message) { throw new IllegalArgumentException("Invalid OpenAI configuration: " + message); }
	@Override public String toString() { return "OpenAiSettings[mode=" + mode + ", credentials=REDACTED]"; }
}
