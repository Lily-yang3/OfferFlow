package dev.offerflow.calendar;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.IdempotencyMapper.Replay;
import dev.offerflow.learning.LearningModels.TaskLink;
import dev.offerflow.learning.LearningModels.TaskStatus;
import dev.offerflow.reminders.ReminderSchedule;
import dev.offerflow.common.AppException;
import dev.offerflow.common.RequestHash;
import dev.offerflow.calendar.CalendarModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CalendarServiceTest {
	@Mock CalendarMapper mapper;
	@Mock ApplicationMapper applications;
	@Mock IdempotencyMapper idempotency;
	@Mock ReminderSchedule reminders;
	CalendarService service;
	final UUID owner = UUID.randomUUID();
	final UUID id = UUID.randomUUID();
	final UUID key = UUID.randomUUID();
	final Instant now = Instant.parse("2026-12-01T00:00:00Z");
	final JsonMapper json = new JsonMapper();

	@BeforeEach
	void setup() {
		service = new CalendarService(mapper, applications, Clock.fixed(now, ZoneOffset.UTC), json, idempotency, reminders);
		when(mapper.lock(owner)).thenReturn(new Settings(7, "UTC", true));
	}

	@Test
	void checksOverlapOnlyAfterAcquiringTheOwnerLockAndDoesNotPublishOnConflict() {
		when(mapper.conflict(eq(owner), any(), any(), isNull())).thenReturn(event(0));
		assertThatThrownBy(() -> service.createEvent(owner, key, input(Kind.INTERVIEW)))
			.isInstanceOfSatisfying(AppException.class, error -> {
				assertThat(error.code()).isEqualTo("CALENDAR_CONFLICT");
				assertThat(error.details()).containsEntry("conflict_id", id.toString()).containsEntry("conflict_title", "Existing event");
			});
		var order = inOrder(mapper, idempotency);
		order.verify(mapper).ensureState(owner);
		order.verify(mapper).lock(owner);
		order.verify(idempotency).replay(owner, "CREATE_CALENDAR_EVENT", key);
		order.verify(mapper).conflict(eq(owner), any(), any(), isNull());
		verify(mapper, never()).insertEvent(any(), any());
		verify(mapper, never()).advance(any());
	}

	@ParameterizedTest @ValueSource(strings = {"partial", "containing", "contained", "identical"})
	void everyOverlappingShapeRejectsWithoutChangingTheCalendar(String shape) {
		var existing = event(2);
		var start = existing.startsAt();
		var end = existing.endsAt();
		var from = switch (shape) { case "partial", "contained" -> start.plusSeconds(1800); case "containing" -> start.minusSeconds(60); default -> start; };
		var to = switch (shape) { case "partial", "containing" -> end.plusSeconds(60); case "contained" -> end.minusSeconds(60); default -> end; };
		var requested = new EventInput("Rejected overlap", Kind.INTERVIEW, from.atOffset(ZoneOffset.UTC), to.atOffset(ZoneOffset.UTC),
			"UTC", null, null, null, null, null);
		when(mapper.conflict(eq(owner), eq(from), eq(to), isNull())).thenAnswer(call ->
			CalendarRules.overlaps(new Interval(existing.startsAt(), existing.endsAt()), new Interval(from, to)) ? existing : null);
		assertThatThrownBy(() -> service.createEvent(owner, key, requested))
			.isInstanceOfSatisfying(AppException.class, failure -> assertThat(failure.code()).isEqualTo("CALENDAR_CONFLICT"));
		assertThat(existing).isEqualTo(event(2));
		verify(mapper, never()).insertEvent(any(), any());
		verify(mapper, never()).editEvent(any(), any());
		verify(mapper, never()).advance(any());
		verify(idempotency, never()).claim(any(), any(), any(), any(), any(), any());
	}

	@Test
	void fixedInterviewDoesNotRequirePreparationAvailability() {
		when(mapper.advance(owner)).thenReturn(1);
		var result = service.createEvent(owner, key, input(Kind.INTERVIEW));
		var saved = org.mockito.ArgumentCaptor.forClass(Event.class);
		verify(mapper).insertEvent(eq(owner), saved.capture());
		assertThat(saved.getValue().id()).isEqualTo(result.id());
		assertThat(saved.getValue().startsAt()).isEqualTo(Instant.parse("2026-12-01T09:00:00Z"));
		verify(mapper, never()).windowsForUpdate(any(), any(), any());
		verify(mapper).advance(owner);
	}

	@Test
	void preparationWithNoWindowsFailsInsteadOfAssumingAllFreeTimeIsAvailable() {
		assertThatThrownBy(() -> service.createEvent(owner, key, input(Kind.PREPARATION)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("OUTSIDE_AVAILABILITY"));
		verify(idempotency, never()).claim(any(), any(), any(), any(), any(), any());
		verify(mapper, never()).insertEvent(any(), any());
	}

	@Test
	void replayIsResolvedBeforeRecheckingAChangedCalendarAndCannotChangeItsContent() {
		var input = input(Kind.INTERVIEW);
		when(idempotency.replay(owner, "CREATE_CALENDAR_EVENT", key)).thenReturn(new Replay(RequestHash.of(json, input), id));
		assertThat(service.createEvent(owner, key, input).id()).isEqualTo(id);
		assertThatThrownBy(() -> service.createEvent(owner, key, input(Kind.COURSE)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
		verify(mapper, never()).conflict(any(), any(), any(), any());
		verify(mapper, never()).advance(any());
	}

	@Test
	void staleEditAndForeignCancellationDoNotMutateEvents() {
		when(mapper.eventForUpdate(owner, id)).thenReturn(event(2));
		assertThatThrownBy(() -> service.editEvent(owner, id, new EditEvent(input(Kind.INTERVIEW), 1L)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
		assertThatThrownBy(() -> service.cancelEvent(owner, UUID.randomUUID(), new VersionInput(0L)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("NOT_FOUND"));
		verify(mapper, never()).editEvent(any(), any());
		verify(mapper, never()).cancelEvent(any(), any(), anyLong(), any());
	}

	@Test
	void removingAnInUseWindowReportsTheAffectedPreparationBeforeAdvancingRevision() {
		var window = new Window(id, "Available", now, now.plusSeconds(86400), "UTC", Status.SCHEDULED, 0, now, now);
		var preparation = new Event(UUID.randomUUID(), "Prep", Kind.PREPARATION, Status.SCHEDULED, now.plusSeconds(3600), now.plusSeconds(7200),
			"UTC", null, null, null, null, 0, now, now, null);
		when(mapper.windowForUpdate(owner, id)).thenReturn(window);
		when(mapper.cancelWindow(owner, id, 0, now)).thenReturn(1);
		when(mapper.preparationsForUpdate(owner, window.startsAt(), window.endsAt())).thenReturn(List.of(preparation));
		assertThatThrownBy(() -> service.cancelWindow(owner, id, new VersionInput(0L)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("AVAILABILITY_IN_USE"));
		verify(mapper, never()).advance(owner);
	}

	@Test
	void taskLinkMustBeOwnedActiveAndUseTheSameApplicationBeforeCheckingTime() {
		var taskId = UUID.randomUUID();
		var base = input(Kind.PREPARATION);
		var linked = new EventInput(base.title(), base.kind(), base.startsAt(), base.endsAt(), base.timeZone(), null, null, null, null, taskId);
		assertThatThrownBy(() -> service.createEvent(owner, key, linked))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("NOT_FOUND"));
		when(mapper.taskLink(owner, taskId)).thenReturn(new TaskLink(UUID.randomUUID(), TaskStatus.PENDING));
		assertThatThrownBy(() -> service.createEvent(owner, key, linked))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("INVALID_TASK_LINK"));
		when(mapper.taskLink(owner, taskId)).thenReturn(new TaskLink(null, TaskStatus.COMPLETED));
		assertThatThrownBy(() -> service.createEvent(owner, key, linked))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("TASK_NOT_ACTIVE"));
		verify(mapper, never()).conflict(any(), any(), any(), any());
		verify(mapper, never()).insertEvent(any(), any());
	}

	private record LegacyEventInput(String title, Kind kind, OffsetDateTime startsAt, OffsetDateTime endsAt,
		String timeZone, UUID applicationId, UUID interviewId, OffsetDateTime deadlineAt, String notes) {}

	@Test
	void anUnlinkedRequestStillReplaysAnIdempotencyHashFromBeforeLearningTasksExisted() {
		var input = input(Kind.INTERVIEW);
		var previous = new LegacyEventInput(input.title(), input.kind(), input.startsAt(), input.endsAt(),
			input.timeZone(), input.applicationId(), input.interviewId(), input.deadlineAt(), input.notes());
		when(idempotency.replay(owner, "CREATE_CALENDAR_EVENT", key)).thenReturn(new Replay(RequestHash.of(json, previous), id));
		assertThat(service.createEvent(owner, key, input).id()).isEqualTo(id);
		verify(mapper, never()).insertEvent(any(), any());
		verify(mapper, never()).advance(any());
	}

	private EventInput input(Kind kind) {
		return new EventInput("Synthetic appointment", kind, OffsetDateTime.parse("2026-12-01T09:00:00Z"),
			OffsetDateTime.parse("2026-12-01T10:00:00Z"), "UTC", null, null, null, null, null);
	}
	private Event event(long version) {
		return new Event(id, "Existing event", Kind.INTERVIEW, Status.SCHEDULED, now.plusSeconds(32400), now.plusSeconds(36000),
			"UTC", null, null, null, null, version, now, now, null);
	}
}
