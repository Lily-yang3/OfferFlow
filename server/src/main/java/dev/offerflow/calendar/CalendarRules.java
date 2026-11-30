package dev.offerflow.calendar;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import org.springframework.http.HttpStatus;
import dev.offerflow.common.AppException;
import dev.offerflow.calendar.CalendarModels.Interval;

public final class CalendarRules {
	private static final Instant MIN = Instant.parse("1000-01-01T00:00:00Z");
	private static final Instant MAX = Instant.parse("9999-12-31T23:59:59.999999Z");
	private CalendarRules() {}

	public static ZoneId zone(String id) {
		if (id == null || !(id.equals("UTC") || id.contains("/")) || !ZoneId.getAvailableZoneIds().contains(id)) {
			throw invalid("INVALID_TIME_ZONE", "请选择有效的 IANA 时区，例如 Asia/Shanghai 或 UTC。");
		}
		return ZoneId.of(id);
	}

	public static Interval interval(OffsetDateTime start, OffsetDateTime end, String timeZone) {
		var zone = zone(timeZone);
		checkOffset(start, zone);
		checkOffset(end, zone);
		checkRange(start.toInstant(), end.toInstant());
		return new Interval(start.toInstant(), end.toInstant());
	}

	public static void checkOffset(OffsetDateTime value, ZoneId zone) {
		if (value == null || !zone.getRules().getValidOffsets(value.toLocalDateTime()).contains(value.getOffset())) {
			throw invalid("INVALID_LOCAL_TIME", "这个本地时间与时区不一致或因夏令时不存在；重复的时刻须明确选择偏移。");
		}
		checkInstant(value.toInstant());
	}

	public static void checkRange(Instant start, Instant end) {
		checkInstant(start);
		checkInstant(end);
		if (!start.isBefore(end)) throw invalid("INVALID_TIME_RANGE", "结束时间必须晚于开始时间。");
	}

	public static void queryRange(Instant start, Instant end) {
		checkRange(start, end);
		if (Duration.between(start, end).compareTo(Duration.ofDays(62)) > 0) {
			throw invalid("RANGE_TOO_LARGE", "单次最多查看 62 天，请缩小日期范围。");
		}
	}

	public static void deadline(Interval interval, OffsetDateTime deadline, String timeZone) {
		if (deadline == null) return;
		checkOffset(deadline, zone(timeZone));
		if (interval.end().isAfter(deadline.toInstant())) {
			throw invalid("AFTER_DEADLINE", "准备安排必须在截止时间之前结束。");
		}
	}

	public static boolean overlaps(Interval first, Interval second) {
		return first.start().isBefore(second.end()) && second.start().isBefore(first.end());
	}

	public static boolean covered(Interval interval, List<Interval> windows) {
		var coveredUntil = interval.start();
		for (var window : windows.stream().sorted(Comparator.comparing(Interval::start)).toList()) {
			if (window.end().isBefore(coveredUntil)) continue;
			if (window.start().isAfter(coveredUntil)) return false;
			if (window.end().isAfter(coveredUntil)) coveredUntil = window.end();
			if (!coveredUntil.isBefore(interval.end())) return true;
		}
		return false;
	}

	private static void checkInstant(Instant value) {
		if (value == null || value.isBefore(MIN) || value.isAfter(MAX) || value.getNano() % 1000 != 0) {
			throw invalid("INVALID_TIME_PRECISION", "时间须在 1000–9999 年之间，精度不超过微秒。");
		}
	}

	static AppException invalid(String code, String message) {
		return new AppException(HttpStatus.BAD_REQUEST, code, message);
	}
}
