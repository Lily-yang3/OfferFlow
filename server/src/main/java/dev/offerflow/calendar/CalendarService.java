package dev.offerflow.calendar;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.applications.ApplicationModels.Created;
import dev.offerflow.applications.ApplicationModels.InterviewInput;
import dev.offerflow.applications.ApplicationModels.InterviewStatus;
import dev.offerflow.applications.ApplicationModels.InterviewView;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.ListQuery;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.common.PageCursor;
import dev.offerflow.common.RequestHash;
import dev.offerflow.learning.LearningModels.TaskStatus;
import dev.offerflow.reminders.ReminderSchedule;
import dev.offerflow.calendar.CalendarModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class CalendarService {
	private final CalendarMapper mapper;
	private final ApplicationMapper applications;
	private final Clock clock;
	private final JsonMapper json;
	private final IdempotencyMapper idempotency;
	private final ReminderSchedule reminders;

	public CalendarService(CalendarMapper mapper, ApplicationMapper applications, Clock clock, JsonMapper json,
			IdempotencyMapper idempotency, ReminderSchedule reminders) {
		this.mapper = mapper;
		this.applications = applications;
		this.clock = clock;
		this.json = json;
		this.idempotency = idempotency;
		this.reminders = reminders;
	}

	@Transactional(readOnly = true)
	public Settings settings(UUID owner) {
		var settings = mapper.settings(owner);
		if (settings == null) throw AppException.notFound();
		return settings;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public CalendarView list(UUID owner, Instant from, Instant to) {
		CalendarRules.queryRange(from, to);
		var settings = settings(owner);
		return new CalendarView(settings, bounded(mapper.events(owner, from, to)), bounded(mapper.windows(owner, from, to)));
	}

	@Transactional(readOnly = true)
	public Page<Event> agenda(UUID owner, Instant from, Instant to, boolean interviewsOnly, String cursor, int limit) {
		CalendarRules.queryRange(from, to);
		return ListQuery.page(mapper.agenda(owner, from, to, interviewsOnly, PageCursor.decode(cursor), limit + 1),
			limit, row -> new PageCursor(row.startsAt(), row.id()));
	}

	@Transactional(readOnly = true)
	public Event event(UUID owner, UUID id) {
		var event = mapper.event(owner, id);
		if (event == null) throw AppException.notFound();
		return event;
	}

	@Transactional(readOnly = true)
	public Window window(UUID owner, UUID id) {
		var window = mapper.window(owner, id);
		if (window == null) throw AppException.notFound();
		return window;
	}

	public Settings updateSettings(@NotNull UUID owner, @NotNull @Valid SettingsInput input) {
		var current = lock(owner);
		if (current.revision() != input.revision()) throw AppException.conflict();
		CalendarRules.zone(input.timeZone());
		if (!current.timeZoneConfirmed() || !current.timeZone().equals(input.timeZone())) {
			mapper.timeZone(owner, input.timeZone());
			mapper.confirmZone(owner);
			advance(owner);
		}
		return settings(owner);
	}

	public Created createEvent(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid EventInput input) {
		lock(owner);
		var hash = RequestHash.of(json, input);
		var replay = replay(owner, "CREATE_CALENDAR_EVENT", key, hash);
		if (replay != null) return replay;
		var now = clock.instant();
		var event = checkedEvent(owner, UUID.randomUUID(), input, 0, now, now, null);
		idempotency.claim(owner, "CREATE_CALENDAR_EVENT", key, hash, event.id(), now);
		mapper.insertEvent(owner, event);
		reminders.changed(owner, event);
		advance(owner);
		return new Created(event.id());
	}

	public Event editEvent(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid EditEvent input) {
		lock(owner);
		var current = mapper.eventForUpdate(owner, id);
		if (current == null) throw AppException.notFound();
		checkVersion(current.version(), input.version());
		active(current.status());
		var next = checkedEvent(owner, id, input.event(), current.version(), current.createdAt(), clock.instant(), id);
		if (mapper.editEvent(owner, next) != 1) throw AppException.conflict();
		reminders.changed(owner, event(owner, id));
		advance(owner);
		return event(owner, id);
	}

	public Event cancelEvent(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid VersionInput input) {
		lock(owner);
		var current = mapper.eventForUpdate(owner, id);
		if (current == null) throw AppException.notFound();
		checkVersion(current.version(), input.version());
		if (current.status() == Status.SCHEDULED) {
			if (mapper.cancelEvent(owner, id, input.version(), clock.instant()) != 1) throw AppException.conflict();
			reminders.changed(owner, event(owner, id));
			advance(owner);
		}
		return event(owner, id);
	}

	public Created createWindow(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid WindowInput input) {
		lock(owner);
		var hash = RequestHash.of(json, input);
		var replay = replay(owner, "CREATE_AVAILABILITY", key, hash);
		if (replay != null) return replay;
		var now = clock.instant();
		var window = checkedWindow(UUID.randomUUID(), input, 0, now, now);
		idempotency.claim(owner, "CREATE_AVAILABILITY", key, hash, window.id(), now);
		mapper.insertWindow(owner, window);
		advance(owner);
		return new Created(window.id());
	}

	public Window editWindow(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid EditWindow input) {
		lock(owner);
		var current = mapper.windowForUpdate(owner, id);
		if (current == null) throw AppException.notFound();
		checkVersion(current.version(), input.version());
		active(current.status());
		var next = checkedWindow(id, input.window(), current.version(), current.createdAt(), clock.instant());
		if (mapper.editWindow(owner, next) != 1) throw AppException.conflict();
		checkAffectedPreparation(owner, current);
		advance(owner);
		return window(owner, id);
	}

	public Window cancelWindow(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid VersionInput input) {
		lock(owner);
		var current = mapper.windowForUpdate(owner, id);
		if (current == null) throw AppException.notFound();
		checkVersion(current.version(), input.version());
		if (current.status() == Status.SCHEDULED) {
			if (mapper.cancelWindow(owner, id, input.version(), clock.instant()) != 1) throw AppException.conflict();
			checkAffectedPreparation(owner, current);
			advance(owner);
		}
		return window(owner, id);
	}

	// Round cancellation and scheduling share the same lock order and transaction.
	public InterviewView editInterview(@NotNull UUID owner, @NotNull UUID application, @NotNull UUID id, @NotNull @Valid InterviewInput input) {
		lock(owner);
		var current = applications.findInterview(owner, application, id);
		if (current == null) throw AppException.notFound();
		checkVersion(current.version(), input.version());
		var now = clock.instant();
		if (applications.editInterview(owner, application, id, input, now) != 1) throw AppException.conflict();
		if (applications.touch(owner, application, now) != 1) throw AppException.notFound();
		if (input.status() == InterviewStatus.CANCELLED) {
			var booking = mapper.forInterview(owner, id);
			if (booking != null) {
				if (mapper.cancelEvent(owner, booking.id(), booking.version(), now) != 1) throw AppException.conflict();
				reminders.changed(owner, event(owner, booking.id()));
				advance(owner);
			}
		}
		reminders.interviewChanged(owner, id);
		return applications.findInterview(owner, application, id);
	}

	// The caller's transaction must outlive this lock through its related resource write.
	@Transactional(propagation = Propagation.MANDATORY)
	public void lockForRelatedWrite(@NotNull UUID owner) {
		lock(owner);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void advanceForRelatedWrite(@NotNull UUID owner) {
		lock(owner);
		advance(owner);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void cancelTaskBooking(@NotNull UUID owner, @NotNull UUID task) {
		lock(owner);
		var booking = mapper.forTask(owner, task);
		if (booking != null) {
			if (mapper.cancelEvent(owner, booking.id(), booking.version(), clock.instant()) != 1) throw AppException.conflict();
			reminders.changed(owner, event(owner, booking.id()));
			advance(owner);
		}
	}

	private Event checkedEvent(UUID owner, UUID id, EventInput input, long version, Instant created, Instant now, UUID exclude) {
		var interval = CalendarRules.interval(input.startsAt(), input.endsAt(), input.timeZone());
		if (input.applicationId() != null && applications.findOwned(owner, input.applicationId()) == null) throw AppException.notFound();
		if (input.interviewId() != null) {
			if (input.applicationId() == null || (input.kind() != Kind.INTERVIEW && input.kind() != Kind.EXAM)) {
				throw CalendarRules.invalid("INVALID_INTERVIEW_LINK", "关联轮次时请选择对应投递，日程类型须为面试或笔试。");
			}
			var status = mapper.interviewStatus(owner, input.applicationId(), input.interviewId());
			if (status == null) throw AppException.notFound();
			if (status != InterviewStatus.PLANNED) {
				throw new AppException(HttpStatus.CONFLICT, "INTERVIEW_NOT_PLANNED", "该轮次已完成或已取消，不能再预约。");
			}
			var booking = mapper.forInterview(owner, input.interviewId());
			if (booking != null && !booking.id().equals(exclude)) {
				throw eventConflict("INTERVIEW_ALREADY_SCHEDULED", "该轮次已有预约，请修改已有日程。", booking);
			}
		}
		if (input.learningTaskId() != null) {
			if (input.kind() != Kind.PREPARATION || input.interviewId() != null) {
				throw CalendarRules.invalid("INVALID_TASK_LINK", "学习任务只能关联自主准备日程，不能同时关联面试轮次。");
			}
			var task = mapper.taskLink(owner, input.learningTaskId());
			if (task == null) throw AppException.notFound();
			if (!Objects.equals(task.applicationId(), input.applicationId())) {
				throw CalendarRules.invalid("INVALID_TASK_LINK", "日程需与学习任务使用相同的关联投递。");
			}
			if (task.status() != TaskStatus.PENDING && task.status() != TaskStatus.IN_PROGRESS) {
				throw new AppException(HttpStatus.CONFLICT, "TASK_NOT_ACTIVE", "任务已完成或取消；如需再次安排，请先重新开始任务。");
			}
			var booking = mapper.forTask(owner, input.learningTaskId());
			if (booking != null && !booking.id().equals(exclude)) {
				throw eventConflict("TASK_ALREADY_SCHEDULED", "该任务已有准备日程，请修改原日程。", booking);
			}
		}
		var conflict = mapper.conflict(owner, interval.start(), interval.end(), exclude);
		if (conflict != null) throw eventConflict("CALENDAR_CONFLICT", "时间与已有日程重叠，请调整后重试。", conflict);
		if (input.kind() == Kind.PREPARATION) {
			CalendarRules.deadline(interval, input.deadlineAt(), input.timeZone());
			requireAvailability(owner, interval, null);
		} else if (input.deadlineAt() != null) {
			throw CalendarRules.invalid("INVALID_DEADLINE", "只有准备安排可以设置准备截止时间。");
		}
		return new Event(id, input.title(), input.kind(), Status.SCHEDULED, interval.start(), interval.end(), input.timeZone(),
			input.applicationId(), input.interviewId(), input.deadlineAt() == null ? null : input.deadlineAt().toInstant(),
			input.notes(), version, created, now, input.learningTaskId());
	}

	private Window checkedWindow(UUID id, WindowInput input, long version, Instant created, Instant now) {
		var interval = CalendarRules.interval(input.startsAt(), input.endsAt(), input.timeZone());
		return new Window(id, input.title(), interval.start(), interval.end(), input.timeZone(), Status.SCHEDULED, version, created, now);
	}

	private void checkAffectedPreparation(UUID owner, Window oldWindow) {
		for (var event : bounded(mapper.preparationsForUpdate(owner, oldWindow.startsAt(), oldWindow.endsAt()))) {
			requireAvailability(owner, new Interval(event.startsAt(), event.endsAt()), event);
		}
	}

	private void requireAvailability(UUID owner, Interval interval, Event affected) {
		var windows = bounded(mapper.windowsForUpdate(owner, interval.start(), interval.end())).stream()
			.map(window -> new Interval(window.startsAt(), window.endsAt())).toList();
		if (!CalendarRules.covered(interval, windows)) {
			if (affected != null) throw eventConflict("AVAILABILITY_IN_USE", "此修改会让已有准备安排失去可用窗口，请先改期或取消该安排。", affected);
			throw new AppException(HttpStatus.CONFLICT, "OUTSIDE_AVAILABILITY", "准备安排须完整位于明确录入的可用窗口内；没有日程不代表有空。");
		}
	}

	private Settings lock(UUID owner) {
		mapper.ensureState(owner);
		var state = mapper.lock(owner);
		if (state == null) throw AppException.notFound();
		return state;
	}

	private void advance(UUID owner) {
		if (mapper.advance(owner) != 1) throw new IllegalStateException("Missing locked calendar state.");
	}

	private Created replay(UUID owner, String operation, UUID key, String hash) {
		var previous = idempotency.replay(owner, operation, key);
		if (previous == null) return null;
		if (!previous.requestHash().equals(hash)) {
			throw new AppException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
		}
		return new Created(previous.resultId());
	}

	private static void checkVersion(long actual, long expected) {
		if (actual != expected) throw AppException.conflict();
	}

	private static void active(Status status) {
		if (status != Status.SCHEDULED) throw new AppException(HttpStatus.CONFLICT, "ALREADY_CANCELLED", "这条记录已取消，不能改期；如有需要，请新建日程。");
	}

	private static <T> List<T> bounded(List<T> items) {
		if (items.size() > 500) throw CalendarRules.invalid("RANGE_TOO_DENSE", "此范围内记录过多，请缩小查看范围或先整理记录。");
		return List.copyOf(items);
	}

	private static AppException eventConflict(String code, String message, Event conflict) {
		return new AppException(HttpStatus.CONFLICT, code, message, Map.of(
			"conflict_id", conflict.id().toString(), "conflict_title", conflict.title(),
			"conflict_start", conflict.startsAt().toString(), "conflict_end", conflict.endsAt().toString()));
	}
}
