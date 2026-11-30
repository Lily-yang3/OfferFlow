package dev.offerflow.learning;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class LearningModels {
	private LearningModels() {}

	public enum TaskStatus { PENDING, IN_PROGRESS, COMPLETED, CANCELLED }
	public enum TaskFilter { OPEN, PENDING, IN_PROGRESS, COMPLETED, CANCELLED }

	public record QuestionInput(@NotBlank @Size(max = 2000) String question,
		@NotNull @Size(max = 20000) String originalAnswer, @Size(max = 2000) String source,
		UUID applicationId, UUID interviewId) {}
	public record AnswerInput(@NotNull @Min(0) Long version, @NotBlank @Size(max = 20000) String answer,
		@Size(max = 2000) String notes) {}
	public record TaskInput(@NotBlank @Size(max = 160) String title, @Size(max = 2000) String notes,
		UUID applicationId, UUID questionId) {}
	public record EditTask(@NotBlank @Size(max = 160) String title, @Size(max = 2000) String notes,
		@NotNull @Min(0) Long version) {}
	public record ChangeTaskStatus(@NotNull TaskStatus status, @NotNull @Min(0) Long version,
		@Min(1) @Max(10080) Integer actualMinutes, @Size(max = 2000) String completionNotes) {}

	public record QuestionSummary(UUID id, String question, String source, UUID applicationId, UUID interviewId,
		long version, Instant createdAt, Instant updatedAt) {}
	public record Question(UUID id, String question, String originalAnswer, String source, UUID applicationId, UUID interviewId,
		long version, Instant createdAt, Instant updatedAt) {}
	public record AnswerRevision(UUID id, long revision, String answer, String notes, Instant createdAt) {}
	public record AnswerPage(List<AnswerRevision> items, Long nextBefore) {}
	public record Task(UUID id, String title, String notes, UUID applicationId, UUID questionId, TaskStatus status,
		long version, Instant createdAt, Instant updatedAt, UUID calendarEventId, Instant scheduledStart,
		Instant scheduledEnd, String scheduledTimeZone, long completionCount, Instant lastCompletedAt) {}
	public record Completion(long taskVersion, Integer actualMinutes, String notes, Instant completedAt) {}
	public record CompletionPage(List<Completion> items, Long nextBefore) {}
	public record TaskLink(UUID applicationId, TaskStatus status) {}
}
