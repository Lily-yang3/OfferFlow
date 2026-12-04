package dev.offerflow.agents;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;
import dev.offerflow.jobs.JobModels;
import dev.offerflow.parsing.UsageModels;
import dev.offerflow.providers.ProviderChoice;
import dev.offerflow.providers.ProviderConsent;

public final class AgentModels {
	private AgentModels() {}

	public enum Scenario { SUCCESS, REPAIR_ONCE, INVALID_RESPONSE, TIMEOUT_UNKNOWN, LOOP_MODELS, LOOP_TOOLS, SLOW_SUCCESS }
	public enum State { QUEUED, RUNNING, RETRY_WAIT, WAITING_INPUT, COMPLETED, FAILED, CANCELLED, EXPIRED }
	public enum Kind { MODEL, TOOL }
	public enum ActionState { STARTED, COMPLETED, REJECTED, UNKNOWN }
	public enum DecisionKind { TOOLS, CONTINUE, WAIT, REPORT }
	public enum Problem {
		MODEL_LIMIT, TOOL_LIMIT, ACTIVE_TIME_LIMIT, BUDGET_EXCEEDED, CONCURRENCY_LIMIT,
		PRICE_UNKNOWN, TIMEOUT_UNKNOWN, INVALID_STRUCTURE, INVALID_CITATION, TOOL_NOT_ALLOWED,
		INVALID_TOOL_ARGUMENTS, UNSUPPORTED_CAPABILITY, SOURCE_OUTDATED, SOURCE_UNAVAILABLE,
		INPUT_UNAVAILABLE, EXECUTION_FAILED, DISPATCH_FAILED, PROVIDER_DISABLED, REFUSED, REJECTED, INPUT_TOO_LARGE, RATE_LIMITED,
		CREDENTIAL_UNAVAILABLE
	}

	public record Selection(@NotNull UUID assetId, UUID revisionId, @NotNull Boolean required) {}
	public record InputRequest(
		@NotBlank @Size(max = 2000) String goal,
		@NotNull @Min(0) Long applicationVersion, @NotNull @Min(0) Long interviewVersion,
		@NotNull @Min(1) Integer materialRevision,
		@NotNull @Size(min = 1, max = 8) List<@NotNull @Valid Selection> sources,
		@NotNull Boolean requireJd, @NotNull Boolean requireResume,
		@NotNull Instant calendarFrom, @NotNull Instant calendarTo) {
		public InputRequest { if (sources != null) sources = List.copyOf(sources); }
	}
	public record Create(@NotNull UUID applicationId, @NotNull UUID interviewId,
		@NotNull @Valid InputRequest input, @NotNull Scenario scenario,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean demoAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) ProviderChoice provider,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean realAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) @Valid ProviderConsent providerConsent) {
		public Create(UUID applicationId, UUID interviewId, InputRequest input, Scenario scenario, Boolean demoAcknowledged) {
			this(applicationId, interviewId, input, scenario, demoAcknowledged, null, null, null);
		}
		@JsonIgnore @AssertTrue public boolean isProviderAcknowledged() { return ProviderChoice.acknowledged(provider, demoAcknowledged, realAcknowledged, providerConsent); }
	}
	public record Resume(@NotNull @Min(0) Long version, @NotNull @Valid InputRequest input,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean demoAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean realAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) @Valid ProviderConsent providerConsent) {
		public Resume(Long version, InputRequest input, Boolean demoAcknowledged) { this(version, input, demoAcknowledged, null, null); }
		@JsonIgnore @AssertTrue public boolean isProviderAcknowledged() {
			return ProviderChoice.acknowledged(null, demoAcknowledged, realAcknowledged, providerConsent)
				|| ProviderChoice.acknowledged(ProviderChoice.OPENAI, demoAcknowledged, realAcknowledged, providerConsent);
		}
	}
	public record VersionInput(@NotNull @Min(0) Long version) {}
	public record Row(UUID id, UUID ownerId, UUID applicationId, UUID interviewId, String modelVersion,
		Scenario scenario, long version, int inputRevision, int executionSequence, int actionSequence, int toolCalls,
		long activeMillis, long heldMillis, long unknownMillis, Problem problem, Instant cancelledAt,
		Instant redactedAt, Instant createdAt, Instant updatedAt, String quoteJson) {}
	public record InputRow(UUID id, UUID ownerId, UUID runId, int revision, String contentJson,
		String contentSha256, Instant createdAt) {}
	public record SourceRow(UUID ownerId, UUID runId, UUID inputId, UUID assetId, long assetVersion,
		UUID documentId, UUID revisionId, boolean requiredSource) {}
	public record Execution(UUID id, UUID ownerId, UUID runId, UUID inputId, int sequence, UUID jobId, Instant createdAt) {}
	public record JobInput(UUID runId, UUID executionId, UUID inputId, int inputRevision) {}
	public record Action(UUID id, UUID ownerId, UUID runId, UUID executionId, UUID inputId, int sequence,
		Kind kind, String name, UUID parentId, Integer toolIndex, UUID stepId, long generation, UUID workerId,
		UUID reservationId, ActionState state, String requestJson, String responseJson, String summary, Problem problem,
		long allowanceMillis, Long elapsedMillis, Instant startedAt, Instant finishedAt, String providerStateJson) {}

	public record Citation(UUID evidenceId, UUID revisionId) {}
	public record Statement(String text, List<Citation> citations) {
		public Statement { if (citations != null) citations = List.copyOf(citations); }
	}
	public record Report(int schemaVersion, String modelVersion, boolean simulated,
		List<Statement> observations, List<Statement> inferences, List<Statement> recommendations,
		List<String> missingInformation, List<Citation> sources) {}
	public record ToolRequest(String name, JsonNode arguments) {}
	public record Decision(DecisionKind kind, List<ToolRequest> tools, Report report,
		List<String> missingInformation, String summary) {}
	public record ModelResponse(Long units, String content, String providerState) {
		public ModelResponse(Long units, String content) { this(units, content, null); }
	}
	public record ModelContext(Row run, InputRequest input, List<SourceRow> sources,
		List<String> missingInformation, List<String> limitations, List<Action> actions) {}
	public record Prepared(Row run, Execution execution, InputRow input, Action action,
		UsageModels.Reservation reservation, ModelContext context) {}
	public record Outcome(UUID runId, UUID executionId, UUID inputId, UUID finalActionId,
		String modelVersion, boolean simulated, DecisionKind kind, Report report, List<String> missingInformation) {}
	public record Limits(int modelRequests, int toolCalls, long activeMillis, int ownerConcurrency, int globalConcurrency) {}
	public record Activity(int toolCalls, long activeMillis, long heldMillis, long unknownMillis) {}
	public record ActionView(UUID id, UUID inputId, int sequence, Kind kind, String name, ActionState state,
		String summary, Problem problem, UUID reservationId, Long elapsedMillis, Instant startedAt) {}
	public record ActionDetail(ActionView action, JsonNode arguments, JsonNode result, boolean outdated) {}
	public record View(UUID id, UUID applicationId, UUID interviewId, long version, String eventCursor, State state,
		String modelVersion, boolean simulated, Scenario scenario, InputRow input, JobModels.JobView job,
		Problem problem, Report report, List<String> missingInformation, boolean outdated, List<String> outdatedReasons,
		UsageModels.Summary usage, Activity activity, Limits limits, List<ActionView> actions, boolean canRetry, boolean canResume) {}
	public record Capabilities(boolean demoEnabled, boolean realProviderEnabled, boolean springAiIntegrated,
		String adapter, String modelVersion, boolean imageInspectionSupported, List<String> tools, Limits defaults,
		String providerMode, String realModelVersion, int realImageLimit, ProviderConsent providerPolicy, boolean usageReconciliationRequired,
		dev.offerflow.providers.DmxApiSettings.Capability dmxapi) {}
	public record HistoryItem(UUID id, int sequence, InputRow input, JobModels.JobView job, Outcome outcome,
		boolean outdated, List<String> outdatedReasons) {}
	public record DerivedReference(UUID runId, UUID inputId, UUID jobId, UUID jobInputId, long jobInputRevision) {}
}
