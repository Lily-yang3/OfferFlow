package dev.offerflow.parsing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.*;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.jobs.JobModels;
import dev.offerflow.providers.ProviderChoice;
import dev.offerflow.providers.ProviderConsent;

public final class ParsingModels {
	private ParsingModels() {}

	public enum Scenario { SUCCESS, RATE_LIMIT_ONCE, TIMEOUT_UNKNOWN, INVALID_RESPONSE }
	public enum Problem {
		RATE_LIMITED, TIMEOUT_UNKNOWN, INVALID_RESPONSE, MISSING_CHUNKS, BUDGET_EXCEEDED,
		PRICE_UNKNOWN, SOURCE_UNAVAILABLE, DISPATCH_FAILED, EXECUTION_FAILED, INPUT_UNAVAILABLE,
		PROVIDER_DISABLED, REFUSED, REJECTED, INPUT_TOO_LARGE, UNSUPPORTED_MEDIA, USAGE_UNAVAILABLE, CREDENTIAL_UNAVAILABLE
	}
	public record Create(@NotNull @Min(0) Long assetVersion, @NotNull Scenario scenario,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean demoAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) ProviderChoice provider,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean realAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) @jakarta.validation.Valid ProviderConsent providerConsent,
		@JsonInclude(JsonInclude.Include.NON_NULL) @Pattern(regexp = "local-[0-9a-f]{40}") String localPolicyId) {
		public Create(Long assetVersion, Scenario scenario, Boolean demoAcknowledged) {
			this(assetVersion, scenario, demoAcknowledged, null, null, null, null);
		}
		public Create(Long assetVersion, Scenario scenario, Boolean demoAcknowledged, ProviderChoice provider,
				Boolean realAcknowledged, ProviderConsent providerConsent) {
			this(assetVersion, scenario, demoAcknowledged, provider, realAcknowledged, providerConsent, null);
		}
		@JsonIgnore @AssertTrue public boolean isProviderAcknowledged() {
			return provider == ProviderChoice.LOCAL_ASR
				? demoAcknowledged == null && Boolean.TRUE.equals(realAcknowledged) && providerConsent == null && localPolicyId != null
				: localPolicyId == null && ProviderChoice.acknowledged(provider, demoAcknowledged, realAcknowledged, providerConsent);
		}
	}
	public record Row(UUID id, UUID ownerId, UUID assetId, UUID rootId, UUID previousId, UUID jobId,
		long sourceVersion, String sourceSha256, String mediaJson, Scenario scenario, String processorVersion,
		String quoteJson, Problem problem, Instant createdAt) {}
	public record Input(UUID parseId, UUID assetId, UUID rootId, String sourceSha256, Scenario scenario) {}
	public record Source(Row row, AssetModels.Media media, UsageModels.Quote quote) {}
	public record Prepared(Source source, UsageModels.Reservation reservation, int attempt) {}

	public record ChunkWindow(int index, long offsetMillis, long durationMillis) {}
	public record Utterance(long startMillis, long endMillis, String text, boolean unrecognized) {}
	public record AudioChunk(int index, List<Utterance> utterances) {}
	public record Fragment(Integer page, String text, boolean unrecognized) {}
	public record LocalRecognition(String engine, String locale, String osVersion, String executableSha256,
		String outputSha256, String modelRevision, long analysisMillis) {}
	public record ProviderResult(Long units, List<AudioChunk> audio, List<Fragment> fragments,
		@JsonInclude(JsonInclude.Include.NON_NULL) LocalRecognition localRecognition) {
		public ProviderResult(Long units, List<AudioChunk> audio, List<Fragment> fragments) { this(units, audio, fragments, null); }
	}
	public record Segment(String id, Long startMillis, Long endMillis, Integer page, String text, boolean unrecognized) {}
	public record Result(UUID parseId, UUID assetId, String sourceSha256, String processorVersion,
		boolean simulated, UUID reservationId, List<Segment> segments,
		@JsonInclude(JsonInclude.Include.NON_NULL) LocalRecognition localRecognition) {
		public Result { if (segments != null) segments = List.copyOf(segments); }
		public Result(UUID parseId, UUID assetId, String sourceSha256, String processorVersion,
				boolean simulated, UUID reservationId, List<Segment> segments) {
			this(parseId, assetId, sourceSha256, processorVersion, simulated, reservationId, segments, null);
		}
	}
	public record View(UUID id, UUID assetId, UUID rootId, UUID previousId, long sourceVersion,
		String sourceSha256, String processorVersion, boolean simulated, Scenario scenario, Instant createdAt,
		JobModels.JobView job, Problem problem, Result result, UsageModels.Summary usage, boolean canRetry) {}
	public record Capabilities(boolean demoEnabled, boolean realProviderEnabled, String processorVersion,
		String providerMode, String realProcessorVersion, List<String> realMedia, boolean audioTimestampsSupported,
		ProviderConsent providerPolicy, boolean usageReconciliationRequired, dev.offerflow.providers.DmxApiSettings.Capability dmxapi,
		dev.offerflow.providers.LocalAsrSettings.Capability localAsr) {}
}
