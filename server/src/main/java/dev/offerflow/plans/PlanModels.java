package dev.offerflow.plans;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import dev.offerflow.agents.AgentModels;
import dev.offerflow.providers.ProviderChoice;

public final class PlanModels {
	private PlanModels() {}

	public enum State { DRAFT, REJECTED, SUBMITTED, SOURCE_UNAVAILABLE }
	public enum ConfirmationState { ACTIVE, EXPIRED, CONSUMED, INVALIDATED }
	public enum SubmissionState { PROCESSING, COMPLETED, FAILED }
	public record Create(@NotNull UUID analysisId, @NotNull @Min(0) Long analysisVersion,
		@NotNull UUID inputId, @NotNull UUID proposalActionId, @NotNull @Min(0) Long calendarRevision,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean demoAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean sourceAcknowledged) {
		public Create(UUID analysisId, Long analysisVersion, UUID inputId, UUID proposalActionId, Long calendarRevision, Boolean demoAcknowledged) {
			this(analysisId, analysisVersion, inputId, proposalActionId, calendarRevision, demoAcknowledged, null);
		}
		@JsonIgnore @AssertTrue public boolean isSourceAcknowledged() {
			return ProviderChoice.acknowledged(null, demoAcknowledged, sourceAcknowledged)
				|| ProviderChoice.acknowledged(ProviderChoice.OPENAI, demoAcknowledged, sourceAcknowledged);
		}
	}
	public record Slot(@NotNull OffsetDateTime startsAt, @NotNull OffsetDateTime endsAt,
		@NotBlank @Size(max = 64) String timeZone) {}
	public record Item(@NotNull UUID id, @NotBlank @Size(max = 160) String title,
		@Size(max = 2000) String notes, @NotBlank @Size(max = 2000) String reason,
		@Min(0) Integer recommendationIndex, @NotNull Integer durationMinutes, OffsetDateTime deadlineAt,
		@Valid Slot slot, @NotNull @Size(max = 2) List<@NotNull Integer> reminderMinutes) {
		public Item { if (reminderMinutes != null) reminderMinutes = List.copyOf(reminderMinutes); }
	}
	public record Edit(@NotNull @Min(0) Long revision, @NotNull @Min(0) Long calendarRevision,
		@NotNull @Size(min = 1, max = 10) List<@NotNull @Valid Item> items) {
		public Edit { if (items != null) items = List.copyOf(items); }
	}
	public record Revision(@NotNull @Min(0) Long revision) {}
	public record Binding(@NotNull @Min(0) Long planRevision, @NotNull UUID inputId,
		@NotNull @Pattern(regexp = "[a-f0-9]{64}") String inputSha256,
		@NotNull @Pattern(regexp = "[a-f0-9]{64}") String sourcesSha256,
		@NotNull @Min(0) Long calendarRevision,
		@NotNull @Pattern(regexp = "[a-f0-9]{64}") String actionsSha256) {}
	public record Confirm(@NotNull @Valid Binding binding) {}
	public record Submit(@NotNull UUID confirmationId, @NotNull @Valid Binding binding) {}
	public record Draft(List<Item> items, List<String> assumptions, AgentModels.Report report) {}
	public record SourceSnapshot(int inputRevision, long analysisVersion, List<AgentModels.SourceRow> sources) {}
	public record Issue(UUID itemId, String code, String message) {}
	public record Assessment(UUID itemId, List<AgentModels.Citation> sources, List<Issue> issues) {}
	public record View(UUID id, UUID analysisId, UUID proposalActionId, long revision, State state, Binding binding,
		List<Item> items, List<Assessment> assessments, List<String> assumptions, boolean simulated,
		List<String> outdatedReasons, boolean canConfirm, Instant createdAt, Instant updatedAt) {}
	public record Row(UUID id, UUID ownerId, UUID analysisId, UUID inputId, UUID proposalActionId,
		long analysisVersion, String inputSha256, String sourcesSha256, String sourcesJson,
		long calendarRevision, String actionsSha256, String bodyJson, long revision, State state,
		Instant redactedAt, Instant createdAt, Instant updatedAt) {
		public Binding binding() { return new Binding(revision, inputId, inputSha256, sourcesSha256, calendarRevision, actionsSha256); }
	}
	public record Confirmation(UUID id, UUID ownerId, UUID planId, long planRevision, UUID inputId,
		String inputSha256, String sourcesSha256, long calendarRevision, String actionsSha256,
		Instant expiresAt, Instant consumedAt, Instant invalidatedAt, Instant createdAt) {
		public Binding binding() { return new Binding(planRevision, inputId, inputSha256, sourcesSha256, calendarRevision, actionsSha256); }
	}
	public record ConfirmationView(UUID id, UUID planId, Binding binding, ConfirmationState state, Instant expiresAt) {}
	public record Resource(UUID itemId, UUID taskId, UUID eventId, List<UUID> reminderIds) {}
	public record ResourceRow(UUID ownerId, UUID planId, UUID itemId, UUID taskId, UUID eventId,
		String generatedTitleSha256, String generatedNotesSha256, boolean taskEditedContentRetained,
		boolean eventEditedContentRetained, int notificationEditedContentRetained, Instant redactedAt) {}
	public record Content(String title, String notes) {}
	public record NoticeContent(UUID id, String title) {}
	public record DeletionImpact(int plans, int tasks, int events, int editedTasksRetained, int editedEventsRetained,
		int editedNotificationsRetained, long completionFactsRetained, boolean tombstoned, boolean planBodiesPurged,
		List<String> affectedDataDomains, String retentionPolicy) {}
	public record Result(List<Resource> resources, long calendarRevision) {}
	public record Submission(UUID id, UUID ownerId, UUID planId, UUID confirmationId, String requestHash,
		SubmissionState state, UUID attemptToken, Instant leaseUntil, String resultJson, String problem,
		Instant createdAt, Instant updatedAt) {}
	public record SubmissionView(UUID id, UUID planId, UUID confirmationId, SubmissionState state,
		Result result, String problem, String resultUrl) {}
}
