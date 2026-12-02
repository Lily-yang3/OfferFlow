package dev.offerflow.reminders;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import dev.offerflow.common.AppException;
import dev.offerflow.reminders.ReminderModels.*;
import static org.assertj.core.api.Assertions.*;

class ReminderRulesTest {
	private final UUID owner = UUID.randomUUID(), application = UUID.randomUUID(), interview = UUID.randomUUID(), event = UUID.randomUUID();
	private final Instant start = Instant.parse("2026-12-03T08:00:00Z");

	@Test void acceptsOffAndExplicitOffsetsButRejectsDuplicatesNullsAndUnknownValues() {
		for (var input : List.of(List.<Integer>of(), List.of(60), List.of(1440), List.of(1440, 60))) ReminderRules.settings(input);
		for (var input : Arrays.asList(null, List.of(0), List.of(60, 60), List.of(1440, 60, 1440), Arrays.asList(60, null))) {
			assertThatThrownBy(() -> ReminderRules.settings(input)).isInstanceOf(AppException.class);
		}
	}

	@Test void twentyFourHoursMeansElapsedTimeAcrossBothDstChanges() {
		var zone = ZoneId.of("America/New_York");
		var spring = ZonedDateTime.of(2026, 3, 8, 10, 0, 0, 0, zone);
		var autumn = ZonedDateTime.of(2026, 11, 1, 10, 0, 0, 0, zone);
		assertThat(ReminderRules.due(spring.toInstant(), 1440).atZone(zone)).isEqualTo(spring.minusHours(24));
		assertThat(ReminderRules.due(spring.toInstant(), 1440).atZone(zone).getHour()).isEqualTo(9);
		assertThat(ReminderRules.due(autumn.toInstant(), 1440).atZone(zone).getHour()).isEqualTo(11);
		assertThat(ReminderRules.due(Instant.parse("2026-11-01T06:30:00Z"), 60))
			.isEqualTo(Instant.parse("2026-11-01T05:30:00Z"));
	}

	@Test void onlyCoalescesWhenTheCloserConfiguredReminderIsDueIncludingItsExactBoundary() {
		var day = row(1440, State.PENDING);
		var hour = row(60, State.PENDING);
		var settings = new Settings(owner, application, interview, true, true, 1);
		assertThat(ReminderRules.coalesced(day, settings, List.of(day, hour), hour.dueAt().minusNanos(1))).isFalse();
		assertThat(ReminderRules.coalesced(day, settings, List.of(day, hour), hour.dueAt())).isTrue();
		assertThat(ReminderRules.coalesced(hour, settings, List.of(day, hour), start.minusSeconds(1))).isFalse();
	}

	@Test void disablingACloserOffsetDoesNotUndoItsAlreadyGeneratedNotice() {
		var day = row(1440, State.PENDING);
		var settings = new Settings(owner, application, interview, false, true, 3);
		assertThat(ReminderRules.coalesced(day, settings, List.of(day, row(60, State.DISABLED)), start.minusSeconds(1))).isFalse();
		assertThat(ReminderRules.coalesced(day, settings, List.of(day, row(60, State.GENERATED)), start.minusSeconds(1))).isTrue();
	}

	private Row row(int offset, State state) {
		return new Row(UUID.randomUUID(), owner, application, interview, event, 0, 1, offset, start,
			ReminderRules.due(start, offset), state, 0, 0, null, null, null);
	}
}
