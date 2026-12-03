package dev.offerflow.agents;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import dev.offerflow.calendar.CalendarModels.*;
import static org.assertj.core.api.Assertions.*;

class SlotProposalTest {
	private static final Instant START = Instant.parse("2026-12-04T09:00:00Z");
	@Test void candidatesReuseHalfOpenConflictsMergedAvailabilityAndDeadlineWithoutFormalWrites() {
		var windows = List.of(window(0, 30), window(30, 120));
		var event = new Event(UUID.randomUUID(), "Existing", Kind.INTERVIEW, Status.SCHEDULED, START.plusSeconds(1800),
			START.plusSeconds(3600), "UTC", null, null, null, null, 0, START, START, null);
		var view = new CalendarView(new Settings(9, "UTC", true), List.of(event), windows);
		var result = AgentTools.propose(view, START, START.plusSeconds(90 * 60), 30);
		assertThat(result.candidates()).extracting(AgentTools.Candidate::startsAt).containsExactly(START, START.plusSeconds(3600));
		assertThat(result.candidates()).allSatisfy(slot -> {
			assertThat(slot.formal()).isFalse();
			assertThat(slot.calendarRevision()).isEqualTo(9);
			assertThat(slot.endsAt()).isBeforeOrEqualTo(START.plusSeconds(90 * 60));
		});
		assertThat(result.formal()).isFalse();
	}
	@Test void unconfirmedTimeZoneAndInsufficientDurationRemainExplicitlyUnavailable() {
		var unknown = new CalendarView(new Settings(0, "UTC", false), List.of(), List.of(window(0, 60)));
		assertThat(AgentTools.propose(unknown, START, START.plusSeconds(3600), 30).status()).isEqualTo("TIME_ZONE_NOT_CONFIRMED");
		var shortWindow = new CalendarView(new Settings(1, "UTC", true), List.of(), List.of(window(0, 29)));
		assertThat(AgentTools.propose(shortWindow, START, START.plusSeconds(3600), 30).status()).isEqualTo("NO_AVAILABLE_SLOT");
	}
	private Window window(int start, int end) {
		return new Window(UUID.randomUUID(), "Synthetic availability", START.plusSeconds(start * 60L), START.plusSeconds(end * 60L),
			"UTC", Status.SCHEDULED, 0, START, START);
	}
}
