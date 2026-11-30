package dev.offerflow.overview;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import dev.offerflow.applications.ApplicationModels.Stage;
import dev.offerflow.calendar.CalendarMapper;
import dev.offerflow.calendar.CalendarRules;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.overview.OverviewMapper.StageCount;

@Service
public class OverviewService {
	public record Overview(Instant generatedAt, String timeZone, boolean timeZoneConfirmed, LocalDate date,
		Instant todayStart, Instant todayEnd, Instant upcomingEnd, long totalApplications, List<StageCount> stages,
		long todayEvents, long upcomingInterviews, long followUps, long openTasks) {}

	private final OverviewMapper mapper;
	private final CalendarMapper events;
	private final CalendarService calendar;
	private final Clock clock;

	public OverviewService(OverviewMapper mapper, CalendarMapper events, CalendarService calendar, Clock clock) {
		this.mapper = mapper;
		this.events = events;
		this.calendar = calendar;
		this.clock = clock;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Overview overview(UUID owner) {
		var settings = calendar.settings(owner);
		var zone = CalendarRules.zone(settings.timeZone());
		var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		var date = now.atZone(zone).toLocalDate();
		var start = date.atStartOfDay(zone).toInstant();
		var end = date.plusDays(1).atStartOfDay(zone).toInstant();
		var upcomingEnd = date.plusDays(7).atStartOfDay(zone).toInstant();
		var counts = new EnumMap<Stage, Long>(Stage.class);
		for (var row : mapper.stages(owner)) counts.put(row.stage(), row.count());
		var stages = Arrays.stream(Stage.values()).map(stage -> new StageCount(stage, counts.getOrDefault(stage, 0L))).toList();
		return new Overview(now, settings.timeZone(), settings.timeZoneConfirmed(), date, start, end, upcomingEnd,
			stages.stream().mapToLong(StageCount::count).sum(), stages,
			events.agendaCount(owner, start, end, false), events.agendaCount(owner, now, upcomingEnd, true),
			mapper.followUps(owner, date), mapper.openTasks(owner));
	}
}
