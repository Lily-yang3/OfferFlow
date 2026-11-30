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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.applications.ApplicationModels.Idempotency;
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
	CalendarService service;
	final UUID owner = UUID.randomUUID();
	final UUID id = UUID.randomUUID();
	final UUID key = UUID.randomUUID();
	final Instant now = Instant.parse("2026-12-01T00:00:00Z");
	final JsonMapper json = new JsonMapper();

	@BeforeEach
	void setup() {
		service = new CalendarService(mapper, applications, Clock.fixed(now, ZoneOffset.UTC), json);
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
		var order = inOrder(mapper);
		order.verify(mapper).ensureState(owner);
		order.verify(mapper).lock(owner);
		order.verify(mapper).replay(owner, "CREATE_CALENDAR_EVENT", key);
		order.verify(mapper).conflict(eq(owner), any(), any(), isNull());
		verify(mapper, never()).insertEvent(any(), any());
		verify(mapper, never()).advance(any());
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
		verify(mapper, never()).claim(any(), any(), any(), any(), any(), any());
		verify(mapper, never()).insertEvent(any(), any());
	}

	@Test
	void replayIsResolvedBeforeRecheckingAChangedCalendarAndCannotChangeItsContent() {
		var input = input(Kind.INTERVIEW);
		when(mapper.replay(owner, "CREATE_CALENDAR_EVENT", key)).thenReturn(new Idempotency(RequestHash.of(json, input), id));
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
			"UTC", null, null, null, null, 0, now, now);
		when(mapper.windowForUpdate(owner, id)).thenReturn(window);
		when(mapper.cancelWindow(owner, id, 0, now)).thenReturn(1);
		when(mapper.preparationsForUpdate(owner, window.startsAt(), window.endsAt())).thenReturn(List.of(preparation));
		assertThatThrownBy(() -> service.cancelWindow(owner, id, new VersionInput(0L)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("AVAILABILITY_IN_USE"));
		verify(mapper, never()).advance(owner);
	}

	private EventInput input(Kind kind) {
		return new EventInput("Synthetic appointment", kind, OffsetDateTime.parse("2026-12-01T09:00:00Z"),
			OffsetDateTime.parse("2026-12-01T10:00:00Z"), "UTC", null, null, null, null);
	}
	private Event event(long version) {
		return new Event(id, "Existing event", Kind.INTERVIEW, Status.SCHEDULED, now.plusSeconds(32400), now.plusSeconds(36000),
			"UTC", null, null, null, null, version, now, now);
	}
}
