package dev.offerflow.jobs;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.*;

public final class JobModels {
	private JobModels() {}

	public enum JobState { QUEUED, RUNNING, RETRY_WAIT, COMPLETED, FAILED, CANCELLED, EXPIRED }
	public enum StepState { BLOCKED, QUEUED, RUNNING, RETRY_WAIT, COMPLETED, FAILED, CANCELLED, EXPIRED }
	public enum PublishState { PENDING, PUBLISHING, PUBLISHED, FAILED }
	public enum Failure { TRANSIENT_FAILURE, PERMANENT_FAILURE, INVALID_RESULT, UNSUPPORTED_STEP, LEASE_EXPIRED }
	public enum PublishFailure { UNKNOWN, NACKED, UNROUTABLE, LEASE_EXPIRED }
	public enum ClaimStatus { ACQUIRED, DUPLICATE, BUSY, NOT_READY, STALE }
	public enum FinishStatus { COMMITTED, DUPLICATE, STALE }

	public record Spec(
		@NotNull @Pattern(regexp = "[a-z][a-z0-9._-]{0,47}") String operation,
		@NotNull @Pattern(regexp = "[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}") String processorVersion,
		@NotBlank @Size(max = 20000) String input,
		@NotNull @Size(min = 1, max = 8) List<@NotNull @Pattern(regexp = "[a-z][a-z0-9._-]{0,47}") String> steps,
		@Min(1) @Max(5) int maxAttempts) {
		public Spec { if (steps != null) steps = List.copyOf(steps); }
	}
	public record VersionInput(@NotNull @Min(0) Long version) {}
	public record InputSnapshot(UUID id, UUID ownerId, long revision, String content, boolean available) {}
	public record JobRow(UUID id, UUID ownerId, String operation, String processorVersion, UUID inputSnapshotId,
		long inputRevision, String definitionHash, JobState state, long version, UUID requestId, Instant createdAt, Instant updatedAt) {}
	public record Step(UUID id, UUID ownerId, UUID jobId, int stepOrder, String name, StepState state, int attempt,
		int maxAttempts, long generation, UUID workerId, Instant leaseUntil, Instant nextAttemptAt, UUID resultId,
		String resultJson, Failure lastError, Instant updatedAt) {}
	public record Envelope(UUID eventId, UUID jobId, UUID stepId, UUID inputSnapshotId, long inputRevision, int attempt, UUID requestId) {}
	public record Checkpoint(String name, UUID resultId, String resultJson) {}
	public record Lease(Envelope event, UUID workerId, long generation, String stepName, String input, List<Checkpoint> checkpoints) {
		public Lease { checkpoints = List.copyOf(checkpoints); }
	}
	public record Claim(ClaimStatus status, Lease lease) {}
	public record OutboxRow(UUID id, UUID ownerId, UUID jobId, UUID stepId, int attempt, PublishState state, int publishAttempts, int publishLimit,
		long generation, UUID publisherId, Instant leaseUntil, Instant availableAt, PublishFailure lastError) {}
	public record Publication(Envelope event, UUID publisherId, long generation) {}
	public record StepView(UUID id, String name, StepState state, int attempt, int maxAttempts, UUID resultId, Failure lastError, Instant nextAttemptAt) {}
	public record DispatchView(UUID id, UUID stepId, int attempt, PublishState state, int publishAttempts, int publishLimit, PublishFailure lastError, Instant availableAt) {}
	public record JobView(UUID id, String operation, String processorVersion, JobState state, long version,
		UUID inputSnapshotId, long inputRevision, boolean inputAvailable, Instant createdAt, Instant updatedAt,
		List<StepView> steps, List<DispatchView> dispatches) {
		public DispatchView failedDispatch() {
			if (!inputAvailable || (state != JobState.QUEUED && state != JobState.RETRY_WAIT)) return null;
			return dispatches.stream().filter(event -> event.state() == PublishState.FAILED
				&& event.publishAttempts() == event.publishLimit() && steps.stream().anyMatch(step -> step.id().equals(event.stepId())
					&& step.attempt() + 1 == event.attempt() && step.attempt() < step.maxAttempts()
					&& (step.state() == StepState.QUEUED || step.state() == StepState.RETRY_WAIT))).findFirst().orElse(null);
		}
	}
}
