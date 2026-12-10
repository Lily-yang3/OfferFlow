package dev.offerflow.parsing;

import java.time.Instant;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;

public final class UsageModels {
	private UsageModels() {}
	public enum State { RESERVED, SETTLED, UNKNOWN }
	public record Limits(long requestMicros, long ownerDailyMicros, long globalDailyMicros) {}
	public record Quote(String currency, String priceVersion, Long unitPriceMicros, long maximumUnits,
		@JsonInclude(JsonInclude.Include.NON_NULL) Limits limits,
		@JsonInclude(JsonInclude.Include.NON_NULL) String policyJson,
		@JsonInclude(JsonInclude.Include.NON_NULL) String scope) {
		public Quote(String currency, String priceVersion, Long unitPriceMicros, long maximumUnits) {
			this(currency, priceVersion, unitPriceMicros, maximumUnits, null, null, null);
		}
		public boolean simulated() {
			if (dev.offerflow.providers.LocalAsrSettings.CURRENCY.equals(currency)
					&& dev.offerflow.providers.LocalAsrSettings.SCOPE.equals(scope) && Long.valueOf(0).equals(unitPriceMicros)) return false;
			if ("DEMO_CREDIT".equals(currency) && scope == null) return true;
			if ("USD".equals(currency) && scope != null && java.util.Set.of("openai", "openai-loopback").contains(scope)) return "openai-loopback".equals(scope);
			if ("CNY".equals(currency) && scope != null && java.util.Set.of("dmxapi", "dmxapi-loopback").contains(scope)) return "dmxapi-loopback".equals(scope);
			throw new IllegalStateException("Unsupported usage provenance");
		}
	}
	public record Budget(String budgetKey, UUID ownerId, long limitMicros, long heldMicros, long settledMicros,
		int callLimit, int calls) {}
	public record Reservation(UUID id, UUID ownerId, UUID parseId, UUID jobId, UUID stepId, long generation,
		UUID workerId, int attempt, String globalKey, String ownerKey, String requestKey, String currency,
		String priceVersion, long unitPriceMicros, long maximumUnits, long reservedMicros, State state,
		Long actualUnits, Long settledMicros, ParsingModels.Problem problem, Instant createdAt, Instant settledAt,
		UUID agentRunId, int callIndex) {
		@org.apache.ibatis.annotations.AutomapConstructor
		public Reservation {}
		public Reservation(UUID id, UUID ownerId, UUID parseId, UUID jobId, UUID stepId, long generation,
				UUID workerId, int attempt, String globalKey, String ownerKey, String requestKey, String currency,
				String priceVersion, long unitPriceMicros, long maximumUnits, long reservedMicros, State state,
				Long actualUnits, Long settledMicros, ParsingModels.Problem problem, Instant createdAt, Instant settledAt) {
			this(id, ownerId, parseId, jobId, stepId, generation, workerId, attempt, globalKey, ownerKey, requestKey,
				currency, priceVersion, unitPriceMicros, maximumUnits, reservedMicros, state, actualUnits, settledMicros,
				problem, createdAt, settledAt, null, 0);
		}
	}
	public record Summary(String currency, long limitMicros, long settledMicros, long reservedMicros,
		long unknownMicros, int calls, int callLimit, long remainingMicros) {}
	public record Slot(UUID ownerId, UUID jobId, UUID stepId, long generation, UUID workerId, UUID runtimeToken) {}
	public record SlotView(UUID jobId, long jobVersion, UUID stepId, long generation, UUID workerId,
		UUID runtimeToken, String state) {}
	public record SlotSummary(java.util.List<SlotView> slots, int ownerLimit, int globalLimit, String recoveryPolicy) {}
	public record Recover(@jakarta.validation.constraints.NotNull @jakarta.validation.constraints.Min(0) Long jobVersion,
		@jakarta.validation.constraints.NotNull UUID workerId) {}
	public record Recovery(UUID id, UUID ownerId, UUID jobId, UUID stepId, long generation, UUID workerId,
		long jobVersion, UUID runtimeToken, long processId, String processStartedAt, String basis, Instant createdAt) {}
}
