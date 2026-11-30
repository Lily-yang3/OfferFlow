package dev.offerflow.applications;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class ApplicationModels {
	private ApplicationModels() {}

	public enum Stage { SAVED, SUBMITTED, INTERVIEWING, OFFER, REJECTED, WITHDRAWN }
	public enum InterviewStatus { PLANNED, COMPLETED, CANCELLED }

	public record CreateApplication(
		@NotBlank @Size(max = 120) String companyName, @NotBlank @Size(max = 160) String jobTitle,
		@Size(max = 120) String source, @Size(max = 2000) String notes, @NotNull Stage stage,
		@NotNull @Size(max = 20000) String jdContent, @NotNull @Size(max = 20000) String resumeContent,
		LocalDate followUpDate) {}

	public record EditApplication(
		@NotBlank @Size(max = 120) String companyName, @NotBlank @Size(max = 160) String jobTitle,
		@Size(max = 120) String source, @Size(max = 2000) String notes, @NotNull Stage stage,
		@NotNull @Min(0) Long version, LocalDate followUpDate) {}

	public record ChangeStage(@NotNull Stage stage, @NotNull @Min(0) Long version) {}
	public record AddMaterials(@NotNull @Min(0) Long version,
		@NotNull @Size(max = 20000) String jdContent, @NotNull @Size(max = 20000) String resumeContent) {}
	public record InterviewInput(@NotBlank @Size(max = 80) String roundName,
		@NotNull InterviewStatus status, @Size(max = 2000) String notes, @NotNull @Min(0) Long version) {}

	public record ApplicationView(UUID id, String companyName, String jobTitle, String source, String notes,
		Stage stage, long version, int materialRevision, Instant createdAt, Instant updatedAt, LocalDate followUpDate) {}
	public record StageHistory(long applicationVersion, Stage fromStage, Stage toStage, Instant changedAt) {}
	public record HistoryPage(List<StageHistory> items, Long nextBefore) {}
	public record MaterialView(int revision, UUID jdSnapshotId, UUID resumeVersionId, String jdContent,
		String resumeContent, Instant createdAt) {}
	public record InterviewView(UUID id, String roundName, InterviewStatus status, String notes,
		long version, Instant createdAt, Instant updatedAt, UUID calendarEventId,
		Instant scheduledStart, Instant scheduledEnd, String scheduledTimeZone) {}
	public record Created(UUID id) {}
	public record Page<T>(List<T> items, String nextCursor) {}
	public record MaterialPage(List<MaterialView> items, Integer nextBefore) {}
	public record Idempotency(String requestHash, UUID resultId) {}
}
