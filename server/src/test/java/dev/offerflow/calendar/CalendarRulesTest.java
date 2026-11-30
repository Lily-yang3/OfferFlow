package dev.offerflow.calendar;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import dev.offerflow.common.AppException;
import dev.offerflow.calendar.CalendarModels.Interval;
import static org.assertj.core.api.Assertions.*;

class CalendarRulesTest {
	@Test
	void adjacentEventsAreAllowedButPartialAndContainingOverlapsAreNot() {
		var first = interval("2026-12-01T09:00:00+08:00", "2026-12-01T10:00:00+08:00", "Asia/Shanghai");
		var adjacent = interval("2026-12-01T10:00:00+08:00", "2026-12-01T11:00:00+08:00", "Asia/Shanghai");
		assertThat(CalendarRules.overlaps(first, adjacent)).isFalse();
		assertThat(CalendarRules.overlaps(adjacent, first)).isFalse();
		assertThat(CalendarRules.overlaps(first, interval("2026-12-01T09:30:00+08:00", "2026-12-01T10:30:00+08:00", "Asia/Shanghai"))).isTrue();
		assertThat(CalendarRules.overlaps(first, interval("2026-12-01T08:00:00+08:00", "2026-12-01T12:00:00+08:00", "Asia/Shanghai"))).isTrue();
	}

	@Test
	void crossDayEventsAreStoredAsInstantsWithoutMovingPureDateLabels() {
		var range = interval("2026-12-01T23:30:00+08:00", "2026-12-02T00:30:00+08:00", "Asia/Shanghai");
		assertThat(range.start()).isEqualTo(Instant.parse("2026-12-01T15:30:00Z"));
		assertThat(range.end()).isEqualTo(Instant.parse("2026-12-01T16:30:00Z"));
	}

	@Test
	void nonexistentSpringForwardLocalTimeIsRejectedRatherThanShifted() {
		assertCode(() -> interval("2026-03-08T02:30:00-05:00", "2026-03-08T04:00:00-04:00", "America/New_York"), "INVALID_LOCAL_TIME");
	}

	@Test
	void theTwoFallBackOccurrencesAreDistinctAndRequireValidOffsets() {
		var early = interval("2026-11-01T01:00:00-04:00", "2026-11-01T01:30:00-04:00", "America/New_York");
		var late = interval("2026-11-01T01:00:00-05:00", "2026-11-01T01:30:00-05:00", "America/New_York");
		assertThat(late.start()).isEqualTo(early.start().plusSeconds(3600));
		assertThat(CalendarRules.overlaps(early, late)).isFalse();
		assertCode(() -> interval("2026-11-01T01:00:00-06:00", "2026-11-01T01:30:00-06:00", "America/New_York"), "INVALID_LOCAL_TIME");
	}

	@Test
	void offsetsAndIanaZonesMustAgreeAndBareOffsetsAreNotZoneSettings() {
		assertCode(() -> interval("2026-12-01T09:00:00Z", "2026-12-01T10:00:00Z", "Asia/Shanghai"), "INVALID_LOCAL_TIME");
		assertCode(() -> CalendarRules.zone("+08:00"), "INVALID_TIME_ZONE");
		assertCode(() -> CalendarRules.zone("Not/AZone"), "INVALID_TIME_ZONE");
	}

	@Test
	void nonpositiveDurationAndUnrepresentablePrecisionAreRejected() {
		assertCode(() -> interval("2026-12-01T10:00:00Z", "2026-12-01T10:00:00Z", "UTC"), "INVALID_TIME_RANGE");
		assertCode(() -> interval("2026-12-01T11:00:00Z", "2026-12-01T10:00:00Z", "UTC"), "INVALID_TIME_RANGE");
		assertCode(() -> interval("2026-12-01T09:00:00.0000001Z", "2026-12-01T10:00:00Z", "UTC"), "INVALID_TIME_PRECISION");
	}

	@Test
	void preparationNeedsCompleteExplicitCoverageAndMayBridgeAdjacentWindows() {
		var prep = plain("09:00", "11:00");
		assertThat(CalendarRules.covered(prep, List.of())).isFalse();
		assertThat(CalendarRules.covered(prep, List.of(plain("09:00", "09:59"), plain("10:00", "11:00")))).isFalse();
		assertThat(CalendarRules.covered(prep, List.of(plain("10:00", "11:00"), plain("09:00", "10:00")))).isTrue();
		assertThat(CalendarRules.covered(prep, List.of(plain("08:00", "10:30"), plain("10:00", "12:00")))).isTrue();
	}

	@Test
	void endingExactlyAtTheDeadlineIsLegalButExceedingItIsNot() {
		var prep = plain("09:00", "10:00");
		CalendarRules.deadline(prep, OffsetDateTime.parse("2026-12-01T10:00:00Z"), "UTC");
		assertCode(() -> CalendarRules.deadline(prep, OffsetDateTime.parse("2026-12-01T09:59:00Z"), "UTC"), "AFTER_DEADLINE");
	}

	private static Interval interval(String start, String end, String zone) {
		return CalendarRules.interval(OffsetDateTime.parse(start), OffsetDateTime.parse(end), zone);
	}
	private static Interval plain(String start, String end) {
		return interval("2026-12-01T" + start + ":00Z", "2026-12-01T" + end + ":00Z", "UTC");
	}
	private static void assertCode(ThrowingCallable operation, String code) {
		assertThatThrownBy(operation).isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo(code));
	}
}
