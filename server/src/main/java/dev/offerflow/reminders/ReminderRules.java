package dev.offerflow.reminders;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import org.springframework.http.HttpStatus;
import dev.offerflow.common.AppException;
import dev.offerflow.reminders.ReminderModels.*;

public final class ReminderRules {
	static final String STEP = "reminder.prepare";
	static final String PROCESSOR = "in-app-v1";
	private ReminderRules() {}

	public static void settings(List<Integer> minutes) {
		if (minutes == null || minutes.size() > 2 || new HashSet<>(minutes).size() != minutes.size()
				|| minutes.stream().anyMatch(value -> value == null || (value != 60 && value != 1440))) {
			throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_REMINDER_OFFSETS", "提前量只能选择 24 小时、1 小时，且不能重复。");
		}
	}

	static Instant due(Instant startsAt, int minutes) {
		if (minutes != 60 && minutes != 1440) throw new IllegalArgumentException("Unsupported reminder offset");
		return startsAt.minus(minutes, ChronoUnit.MINUTES);
	}

	static boolean coalesced(Row row, Settings settings, List<Row> siblings, Instant now) {
		return siblings.stream().anyMatch(other -> other.offsetMinutes() < row.offsetMinutes()
			&& (other.state() == State.GENERATED || (settings.includes(other.offsetMinutes()) && !other.dueAt().isAfter(now))));
	}

	static Input input(Row row, java.util.UUID run) {
		return new Input(row.id(), run, row.generation(), row.eventId(), row.eventVersion(),
			row.settingsVersion(), row.offsetMinutes(), row.startsAt(), row.dueAt());
	}
}
