package dev.offerflow.parsing;

import java.time.Instant;
import java.util.UUID;

public final class UsageModels {
	private UsageModels() {}
	public enum State { RESERVED, SETTLED, UNKNOWN }
	public record Quote(String currency, String priceVersion, Long unitPriceMicros, long maximumUnits) {}
	public record Budget(String budgetKey, UUID ownerId, long limitMicros, long heldMicros, long settledMicros,
		int callLimit, int calls) {}
	public record Reservation(UUID id, UUID ownerId, UUID parseId, UUID jobId, UUID stepId, long generation,
		UUID workerId, int attempt, String globalKey, String ownerKey, String requestKey, String currency,
		String priceVersion, long unitPriceMicros, long maximumUnits, long reservedMicros, State state,
		Long actualUnits, Long settledMicros, ParsingModels.Problem problem, Instant createdAt, Instant settledAt) {}
	public record Summary(String currency, long limitMicros, long settledMicros, long reservedMicros,
		long unknownMicros, int calls, int callLimit, long remainingMicros) {}
}
