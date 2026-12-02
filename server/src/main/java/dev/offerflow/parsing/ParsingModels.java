package dev.offerflow.parsing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.*;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.jobs.JobModels;

public final class ParsingModels {
	private ParsingModels() {}

	public enum Scenario { SUCCESS, RATE_LIMIT_ONCE, TIMEOUT_UNKNOWN, INVALID_RESPONSE }
	public enum Problem {
		RATE_LIMITED, TIMEOUT_UNKNOWN, INVALID_RESPONSE, MISSING_CHUNKS, BUDGET_EXCEEDED,
		PRICE_UNKNOWN, SOURCE_UNAVAILABLE, DISPATCH_FAILED, EXECUTION_FAILED, INPUT_UNAVAILABLE
	}
	public record Create(@NotNull @Min(0) Long assetVersion, @NotNull Scenario scenario,
		@NotNull @AssertTrue Boolean demoAcknowledged) {}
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
	public record ProviderResult(Long units, List<AudioChunk> audio, List<Fragment> fragments) {}
	public record Segment(String id, Long startMillis, Long endMillis, Integer page, String text, boolean unrecognized) {}
	public record Result(UUID parseId, UUID assetId, String sourceSha256, String processorVersion,
		boolean simulated, UUID reservationId, List<Segment> segments) {
		public Result { if (segments != null) segments = List.copyOf(segments); }
	}
	public record View(UUID id, UUID assetId, UUID rootId, UUID previousId, long sourceVersion,
		String sourceSha256, String processorVersion, boolean simulated, Scenario scenario, Instant createdAt,
		JobModels.JobView job, Problem problem, Result result, UsageModels.Summary usage, boolean canRetry) {}
	public record Capabilities(boolean demoEnabled, boolean realProviderEnabled, String processorVersion) {}
}
