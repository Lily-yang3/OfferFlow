package dev.offerflow.providers;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.common.AppException;
import dev.offerflow.common.RequestHash;
import dev.offerflow.parsing.UsageModels;
import dev.offerflow.providers.OpenAiSettings.Mode;

@ConfigurationProperties("offerflow.dmxapi")
public record DmxApiSettings(
	@DefaultValue("DISABLED") Mode mode,
	@DefaultValue("https://www.dmxapi.cn/v1") URI endpoint,
	boolean reviewEnabled, boolean audioEnabled, String reviewModel, String audioModel,
	long fixtureInputMillionMicros, Long fixtureCachedInputMillionMicros, long fixtureOutputMillionMicros,
	@DefaultValue("16384") int fixtureMaxInputTokens, @DefaultValue("2048") int maxOutputTokens,
	long fixtureAudioMaximumMicros, long requestBudgetMicros, long ownerDailyBudgetMicros, long globalDailyBudgetMicros,
	boolean keychainReadApproved, @DefaultValue("KEYCHAIN") CredentialSource credentialSource,
	boolean externalCallsApproved, String approvalReference, String reviewContractVersion, long externalReviewMaximumMicros) {
	public static final String REVIEW_VERSION = "dmxapi-review-v1";
	public static final String PARSE_VERSION = "dmxapi-audio-v1";
	public static final String TEXT_CONTRACT = "qwen-plus-text-2026-12-09-v1";
	public static final int TEXT_MAX_INPUT_TOKENS = 140_000;
	public static final int TEXT_MAX_REQUEST_BYTES = 131_072;
	// Published-contract envelope, not an invoice: 140k input (all three rates), 10k output, 5 micro-CNY rounding.
	public static final long TEXT_CONTRACT_CEILING_MICROS = 283_205;
	public enum Channel { REVIEW, AUDIO }
	public enum CredentialSource { KEYCHAIN, ENV }
	public enum Unavailable { DISABLED, CONTRACT_UNVERIFIED, RECOVERY_USAGE_RECONCILIATION_REQUIRED }
	public record Capability(Mode mode, boolean configured, boolean enabled, String modelVersion, String model,
		String currency, ProviderConsent policy, Unavailable unavailableReason) {}
	public record Policy(Channel channel, Mode mode, String endpoint, String model, String authentication,
		String billingContract, long fixtureInputMillionMicros, Long fixtureCachedInputMillionMicros,
		long fixtureOutputMillionMicros, int fixtureMaxInputTokens, int maxOutputTokens,
		long fixtureAudioMaximumMicros, UsageModels.Limits limits,
		@JsonInclude(JsonInclude.Include.NON_NULL) ExternalContract externalContract) {}
	public record ExternalContract(boolean approved, String approvalReference, String version, long maximumMicros,
		CredentialSource credentialSource, boolean keychainReadApproved) {}

	public boolean configured(Channel channel) {
		return mode != Mode.DISABLED && (channel == Channel.REVIEW ? reviewEnabled : audioEnabled);
	}

	public boolean ready(Channel channel) {
		return configured(channel) && (mode == Mode.LOOPBACK || channel == Channel.REVIEW && externalReviewReady());
	}

	private boolean externalReviewReady() {
		return mode == Mode.EXTERNAL && externalCallsApproved && "qwen-plus".equals(reviewModel)
			&& TEXT_CONTRACT.equals(reviewContractVersion) && approvalReference != null
			&& approvalReference.matches("[A-Za-z0-9][A-Za-z0-9:._/-]{0,159}")
			&& endpoint != null && "https".equals(endpoint.getScheme()) && "www.dmxapi.cn".equals(endpoint.getHost())
			&& (endpoint.getPort() == -1 || endpoint.getPort() == 443) && "/v1".equals(endpoint.getRawPath())
			&& endpoint.getUserInfo() == null && endpoint.getQuery() == null && endpoint.getFragment() == null
			&& maxOutputTokens > 0 && maxOutputTokens <= 8192 && validBudgets()
			&& externalReviewMaximumMicros >= TEXT_CONTRACT_CEILING_MICROS && externalReviewMaximumMicros <= requestBudgetMicros;
	}

	public void validate() {
		if (mode == null) invalid("an explicit supported mode is required");
		if (credentialSource == null) invalid("credential source must be KEYCHAIN or ENV");
		if (mode == Mode.DISABLED) return;
		if (endpoint == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
				|| !"/v1".equals(endpoint.getPath())) invalid("endpoint must be an explicit /v1 base without credentials, query or fragment");
		if (mode == Mode.LOOPBACK) {
			if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())
					|| endpoint.getPort() < 1024 || endpoint.getPort() > 65535) invalid("loopback requires a literal local IPv4 endpoint and an explicit unprivileged port");
		} else if (!"https".equals(endpoint.getScheme()) || !"www.dmxapi.cn".equals(endpoint.getHost())
				|| (endpoint.getPort() != -1 && endpoint.getPort() != 443)) {
			invalid("external configuration only accepts the exact domestic HTTPS destination");
		}
		if (reviewEnabled && !model(reviewModel) || audioEnabled && !model(audioModel)) invalid("each selected channel needs an explicit model");
		if (mode == Mode.EXTERNAL) {
			if (externalCallsApproved && (!reviewEnabled || !externalReviewReady())) {
				invalid("external approval requires the versioned qwen-plus text contract, an approval reference and bounded CNY limits");
			}
			return;
		}
		if (!reviewEnabled && !audioEnabled) return;
		if (!validBudgets()) invalid("fixture CNY budget limits are invalid");
		if (reviewEnabled) {
			if (!price(fixtureInputMillionMicros) || !price(fixtureOutputMillionMicros)
					|| fixtureCachedInputMillionMicros != null && (fixtureCachedInputMillionMicros < 0
						|| fixtureCachedInputMillionMicros > fixtureInputMillionMicros)
					|| fixtureMaxInputTokens < 1 || fixtureMaxInputTokens > 128_000
					|| maxOutputTokens < 1 || maxOutputTokens > 8192) invalid("explicit synthetic Chat prices and limits are required");
			if (responseMaximum() > requestBudgetMicros) invalid("the fixture budget cannot reserve one bounded Chat response");
		}
		if (audioEnabled && (fixtureAudioMaximumMicros < 1 || fixtureAudioMaximumMicros > requestBudgetMicros)) {
			invalid("an explicit synthetic audio reservation is required; it is not a real audio tariff");
		}
	}

	public void requireReady(Channel channel) {
		if (!ready(channel)) throw new ProviderFailure(ProviderFailure.Problem.DISABLED, 0L);
	}

	public Capability capability(Channel channel, JsonMapper json, boolean recoveryBlocked) {
		var unavailable = !configured(channel) ? Unavailable.DISABLED : !ready(channel) ? Unavailable.CONTRACT_UNVERIFIED
			: recoveryBlocked ? Unavailable.RECOVERY_USAGE_RECONCILIATION_REQUIRED : null;
		return new Capability(mode, configured(channel), unavailable == null,
			channel == Channel.REVIEW ? REVIEW_VERSION : PARSE_VERSION, channel == Channel.REVIEW ? reviewModel : audioModel,
			"CNY", consent(channel, json), unavailable);
	}

	public Policy policy(Channel channel) {
		requireReady(channel);
		var external = mode == Mode.EXTERNAL;
		return new Policy(channel, mode, endpoint.toString(), channel == Channel.REVIEW ? reviewModel : audioModel,
			channel == Channel.REVIEW ? "BEARER" : "RAW_KEY",
			external ? "PUBLIC_QWEN_PLUS_TEXT_CEILING_ACCOUNT_CHARGE_UNKNOWN" : "LOCAL_SYNTHETIC_FIXTURE_ONLY",
			!external && channel == Channel.REVIEW ? fixtureInputMillionMicros : 0,
			!external && channel == Channel.REVIEW ? fixtureCachedInputMillionMicros : null,
			!external && channel == Channel.REVIEW ? fixtureOutputMillionMicros : 0,
			!external && channel == Channel.REVIEW ? fixtureMaxInputTokens : 0, channel == Channel.REVIEW ? maxOutputTokens : 0,
			channel == Channel.AUDIO ? fixtureAudioMaximumMicros : 0,
			new UsageModels.Limits(requestBudgetMicros, ownerDailyBudgetMicros, globalDailyBudgetMicros),
			external ? new ExternalContract(externalCallsApproved, approvalReference, reviewContractVersion,
				externalReviewMaximumMicros, credentialSource, keychainReadApproved) : null);
	}

	public ProviderConsent consent(Channel channel, JsonMapper json) {
		return ready(channel) ? new ProviderConsent(mode, "dmxapi-" + RequestHash.of(json, policy(channel)).substring(0, 40)) : null;
	}

	public void requireConsent(Channel channel, ProviderConsent acknowledged, JsonMapper json) {
		requireReady(channel);
		if (acknowledged == null || !acknowledged.equals(consent(channel, json))) {
			throw new AppException(HttpStatus.CONFLICT, "PROVIDER_POLICY_CHANGED",
				"处理通道、模式或配置已变化，请重新核对并明确确认；不会升级旧同意。");
		}
	}

	public UsageModels.Quote reviewQuote(JsonMapper json) {
		requireReady(Channel.REVIEW);
		return quote(Channel.REVIEW, json, responseMaximum());
	}

	public UsageModels.Quote parseQuote(JsonMapper json, AssetModels.Media media) {
		requireReady(Channel.AUDIO);
		if (media.format().kind() != AssetModels.Kind.AUDIO) throw new ProviderFailure(ProviderFailure.Problem.UNSUPPORTED_MEDIA, 0L);
		if (media.bytes() < 1 || media.bytes() > OpenAiSettings.MAX_AUDIO_BYTES || media.durationMillis() == null
				|| media.durationMillis() < 1 || media.durationMillis() > 3_600_000) {
			throw new ProviderFailure(ProviderFailure.Problem.INPUT_TOO_LARGE, 0L);
		}
		return quote(Channel.AUDIO, json, fixtureAudioMaximumMicros);
	}

	private UsageModels.Quote quote(Channel channel, JsonMapper json, long maximum) {
		var policy = policy(channel);
		if (maximum < 1 || maximum > requestBudgetMicros) throw new ProviderFailure(ProviderFailure.Problem.BUDGET_EXCEEDED, 0L);
		return new UsageModels.Quote("CNY", consent(channel, json).policyId(), 1L, maximum, policy.limits(),
			json.writeValueAsString(policy), mode == Mode.EXTERNAL ? "dmxapi" : "dmxapi-loopback");
	}

	public long responseMaximum() {
		return mode == Mode.EXTERNAL ? externalReviewMaximumMicros
			: Math.addExact(amount(fixtureMaxInputTokens, fixtureInputMillionMicros), amount(maxOutputTokens, fixtureOutputMillionMicros));
	}

	public Long responseEstimate(long input, long output, long cached) {
		if (input < 0 || input > (mode == Mode.EXTERNAL ? TEXT_MAX_INPUT_TOKENS : fixtureMaxInputTokens)
				|| output < 0 || output > maxOutputTokens || cached < 0 || cached > input) {
			throw new ProviderFailure(ProviderFailure.Problem.INVALID_RESPONSE);
		}
		if (mode == Mode.EXTERNAL) return null;
		if (cached > 0 && fixtureCachedInputMillionMicros == null) return null;
		var priced = BigDecimal.valueOf(input - cached).multiply(BigDecimal.valueOf(fixtureInputMillionMicros));
		if (cached > 0) priced = priced.add(BigDecimal.valueOf(cached).multiply(BigDecimal.valueOf(fixtureCachedInputMillionMicros)));
		return Math.addExact(priced.divide(BigDecimal.valueOf(1_000_000), 0, RoundingMode.CEILING).longValueExact(),
			amount(output, fixtureOutputMillionMicros));
	}

	private static long amount(long units, long price) {
		return BigDecimal.valueOf(units).multiply(BigDecimal.valueOf(price))
			.divide(BigDecimal.valueOf(1_000_000), 0, RoundingMode.CEILING).longValueExact();
	}
	private static boolean model(String value) { return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}"); }
	private static boolean price(long value) { return value > 0 && value <= 1_000_000_000; }
	private boolean validBudgets() {
		return requestBudgetMicros > 0 && requestBudgetMicros <= ownerDailyBudgetMicros
			&& ownerDailyBudgetMicros <= globalDailyBudgetMicros && globalDailyBudgetMicros <= 1_000_000_000_000L;
	}
	private static void invalid(String message) { throw new IllegalArgumentException("Invalid DMXAPI configuration: " + message); }
	@Override public String toString() { return "DmxApiSettings[mode=" + mode + ", credentialSource=" + credentialSource + ", credentials=REDACTED]"; }
}
