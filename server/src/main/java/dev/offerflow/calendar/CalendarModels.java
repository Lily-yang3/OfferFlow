package dev.offerflow.calendar;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class CalendarModels {
	private CalendarModels() {}

	public enum Kind { INTERVIEW, EXAM, COURSE, PREPARATION, OTHER }
	public enum Status { SCHEDULED, CANCELLED }

	public record Settings(long revision, String timeZone, boolean timeZoneConfirmed) {}
	public record SettingsInput(@NotBlank @Size(max = 64) String timeZone, @NotNull @Min(0) Long revision) {}
	public record VersionInput(@NotNull @Min(0) Long version) {}
	public record EventInput(
		@NotBlank @Size(max = 160) String title, @NotNull Kind kind,
		@NotNull OffsetDateTime startsAt, @NotNull OffsetDateTime endsAt,
		@NotBlank @Size(max = 64) String timeZone,
		UUID applicationId, UUID interviewId, OffsetDateTime deadlineAt, @Size(max = 2000) String notes,
		// Preserve pre-learning idempotency hashes for requests without a task link.
		@JsonInclude(JsonInclude.Include.NON_NULL) UUID learningTaskId) {}
	public record EditEvent(@NotNull @jakarta.validation.Valid EventInput event, @NotNull @Min(0) Long version) {}
	public record WindowInput(
		@NotBlank @Size(max = 160) String title, @NotNull OffsetDateTime startsAt, @NotNull OffsetDateTime endsAt,
		@NotBlank @Size(max = 64) String timeZone) {}
	public record EditWindow(@NotNull @jakarta.validation.Valid WindowInput window, @NotNull @Min(0) Long version) {}

	public record Event(UUID id, String title, Kind kind, Status status, Instant startsAt, Instant endsAt,
		String timeZone, UUID applicationId, UUID interviewId, Instant deadlineAt, String notes,
		long version, Instant createdAt, Instant updatedAt, UUID learningTaskId) {}
	public record Window(UUID id, String title, Instant startsAt, Instant endsAt, String timeZone,
		Status status, long version, Instant createdAt, Instant updatedAt) {}
	public record CalendarView(Settings settings, List<Event> events, List<Window> availability) {}
	public record Interval(Instant start, Instant end) {}
}
