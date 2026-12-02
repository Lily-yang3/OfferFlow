package dev.offerflow.reminders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.*;
import dev.offerflow.applications.ApplicationModels.InterviewView;

public final class ReminderModels {
	private ReminderModels() {}

	public enum State { PENDING, QUEUED, GENERATED, DISABLED, SUPERSEDED, INACTIVE, COALESCED, EXPIRED, FAILED }
	public enum Problem { DISPATCH_FAILED, EXECUTION_FAILED, INPUT_UNAVAILABLE, INVALID_RESULT }
	public enum Context { CURRENT, UPDATED, CANCELLED, COMPLETED, STARTED }
	public record Settings(UUID ownerId, UUID applicationId, UUID interviewId, boolean oneHour, boolean oneDay, long version) {
		public List<Integer> minutes() { return oneDay ? (oneHour ? List.of(1440, 60) : List.of(1440)) : (oneHour ? List.of(60) : List.of()); }
		public boolean includes(int minutes) { return minutes == 60 ? oneHour : minutes == 1440 && oneDay; }
	}
	public record SettingsInput(@NotNull @Size(max = 2) List<@NotNull Integer> minutes, @NotNull @Min(0) Long version) {
		public SettingsInput { if (minutes != null) minutes = List.copyOf(minutes); }
	}
	public record VersionInput(@NotNull @Min(0) Long version) {}
	public record Row(UUID id, UUID ownerId, UUID applicationId, UUID interviewId, UUID eventId,
		long eventVersion, long settingsVersion, int offsetMinutes, Instant startsAt, Instant dueAt,
		State state, long generation, long version, UUID jobId, Problem problem, Instant generatedAt) {}
	public record Run(UUID id, UUID ownerId, UUID reminderId, long generation, UUID jobId) {}
	public record Input(UUID reminderId, UUID runId, long generation, UUID eventId, long eventVersion,
		long settingsVersion, int offsetMinutes, Instant startsAt, Instant dueAt) {}
	public record Proof(UUID reminderId, UUID runId, long generation) {}
	public record Candidate(UUID ownerId, UUID id) {}
	public record View(UUID id, int offsetMinutes, Instant dueAt, State state, long version,
		Problem problem, Instant generatedAt, boolean canRetry) {}
	public record SettingsView(InterviewView interview, List<Integer> minutes, long version, List<View> reminders) {}
	public record Notice(UUID id, UUID applicationId, UUID interviewId, UUID eventId, String companyName,
		String roundName, String eventTitle, Instant startsAt, Instant dueAt, int offsetMinutes,
		Instant createdAt, Instant readAt, Context context) {}
	public record Unread(long unreadCount, Instant checkedAt) {}
}
