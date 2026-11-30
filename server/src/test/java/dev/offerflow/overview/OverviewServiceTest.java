package dev.offerflow.overview;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import dev.offerflow.applications.ApplicationModels.Stage;
import dev.offerflow.calendar.CalendarMapper;
import dev.offerflow.calendar.CalendarModels.Settings;
import dev.offerflow.calendar.CalendarService;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OverviewServiceTest {
	private record DaySample(String now, long hours) {}

	@Test
	void dayBoundariesFollowTheUsersZoneAcrossShortAndLongDstDays() {
		var owner = UUID.randomUUID();
		var calendar = mock(CalendarService.class);
		var events = mock(CalendarMapper.class);
		var mapper = mock(OverviewMapper.class);
		when(calendar.settings(owner)).thenReturn(new Settings(0, "America/New_York", true));
		when(mapper.stages(owner)).thenReturn(List.of());
		for (var sample : List.of(new DaySample("2026-03-08T12:00:00Z", 23), new DaySample("2026-11-01T12:00:00Z", 25))) {
			var now = Instant.parse(sample.now());
			var result = new OverviewService(mapper, events, calendar, Clock.fixed(now, ZoneOffset.UTC)).overview(owner);
			assertThat(Duration.between(result.todayStart(), result.todayEnd()).toHours()).isEqualTo(sample.hours());
			assertThat(result.todayStart().atZone(java.time.ZoneId.of(result.timeZone())).getHour()).isZero();
			verify(events).agendaCount(owner, result.todayStart(), result.todayEnd(), false);
			verify(events).agendaCount(owner, now, result.upcomingEnd(), true);
		}
	}

	@Test
	void usesAllStageCountsRatherThanALimitedPageAndKeepsMissingStagesAtZero() {
		var owner = UUID.randomUUID();
		var calendar = mock(CalendarService.class);
		var mapper = mock(OverviewMapper.class);
		var events = mock(CalendarMapper.class);
		when(calendar.settings(owner)).thenReturn(new Settings(0, "Asia/Shanghai", false));
		when(mapper.stages(owner)).thenReturn(List.of(new OverviewMapper.StageCount(Stage.SAVED, 102), new OverviewMapper.StageCount(Stage.OFFER, 3)));
		when(mapper.openTasks(owner)).thenReturn(75L);
		var result = new OverviewService(mapper, events, calendar, Clock.fixed(Instant.parse("2026-01-01T17:30:00.123456789Z"), ZoneOffset.UTC)).overview(owner);
		assertThat(result.date().toString()).isEqualTo("2026-01-02");
		assertThat(result.totalApplications()).isEqualTo(105);
		assertThat(result.openTasks()).isEqualTo(75);
		assertThat(result.stages()).hasSize(6);
		assertThat(result.stages().stream().filter(row -> row.stage() == Stage.REJECTED).findFirst().orElseThrow().count()).isZero();
		assertThat(result.timeZoneConfirmed()).isFalse();
		assertThat(result.generatedAt()).isEqualTo(Instant.parse("2026-01-01T17:30:00.123456Z"));
		dev.offerflow.calendar.CalendarRules.queryRange(result.generatedAt(), result.upcomingEnd());
		verify(mapper).followUps(owner, result.date());
	}
}
