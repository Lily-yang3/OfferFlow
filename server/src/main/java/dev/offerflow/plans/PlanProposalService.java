package dev.offerflow.plans;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import dev.offerflow.agents.AgentModels;
import dev.offerflow.agents.AgentTools;
import dev.offerflow.calendar.CalendarModels;
import dev.offerflow.calendar.CalendarRules;
import dev.offerflow.common.AppException;
import dev.offerflow.reminders.ReminderRules;
import dev.offerflow.plans.PlanModels.*;

@Service
public class PlanProposalService {
	public record Parameters(Instant from, Instant to, int durationMinutes, Instant deadline) {}

	public Draft propose(AgentModels.Report report, Parameters parameters, CalendarModels.CalendarView calendar, Instant now) {
		var items = new ArrayList<Item>();
		var events = new ArrayList<>(calendar.events());
		var zone = CalendarRules.zone(calendar.settings().timeZone());
		var from = parameters.from().isAfter(now) ? parameters.from() : now;
		for (int index = 0; index < report.recommendations().size(); index++) {
			var recommendation = report.recommendations().get(index);
			Slot slot = null;
			if (parameters.durationMinutes() >= 1 && parameters.durationMinutes() <= 240
					&& parameters.deadline() != null && from.isBefore(parameters.deadline())) {
				var proposed = AgentTools.propose(new CalendarModels.CalendarView(calendar.settings(), events, calendar.availability()),
					from, parameters.deadline(), parameters.durationMinutes());
				if (!proposed.candidates().isEmpty()) {
					var candidate = proposed.candidates().getFirst();
					slot = new Slot(candidate.startsAt().atZone(zone).toOffsetDateTime(),
						candidate.endsAt().atZone(zone).toOffsetDateTime(), zone.getId());
					events.add(new CalendarModels.Event(UUID.randomUUID(), "", CalendarModels.Kind.PREPARATION,
						CalendarModels.Status.SCHEDULED, candidate.startsAt(), candidate.endsAt(), zone.getId(),
						null, null, parameters.deadline(), null, 0, now, now, null));
				}
			}
			var text = recommendation.text();
			var title = text.strip();
			var end = Math.min(160, title.length());
			if (end < title.length() && Character.isHighSurrogate(title.charAt(end - 1))) end--;
			items.add(new Item(UUID.randomUUID(), title.substring(0, end), null, text, index,
				parameters.durationMinutes(), parameters.deadline() == null ? null : parameters.deadline().atZone(zone).toOffsetDateTime(),
				slot, List.of()));
		}
		return new Draft(List.copyOf(items), List.of(
			dev.offerflow.agents.AgentRules.VERSION.equals(report.modelVersion())
				? "DETERMINISTIC_JAVA_STUB / DEMO_CREDIT: suggestions are not model-quality evidence."
				: report.simulated() ? dev.offerflow.providers.ProviderChoice.review(report.modelVersion()).name()
					+ "_PROTOCOL_LOOPBACK: protocol validation is not evidence of model quality or provider billing."
				: dev.offerflow.providers.ProviderChoice.review(report.modelVersion()).name()
					+ "_PROTOCOL: review every citation and suggestion; configured "
					+ dev.offerflow.providers.ProviderChoice.review(report.modelVersion()).currency() + " estimates are not provider invoices.",
			"Duration and deadline come from the selected read-only proposal; neither is a completion or mastery fact.",
			"No explicit availability means no schedulable time. Only an authenticated version-bound confirmation creates resources."), report);
	}

	public List<Assessment> assess(Draft draft, AgentModels.Report report, AgentModels.InputRequest input,
			CalendarModels.CalendarView calendar, Instant now) {
		var result = new ArrayList<Assessment>();
		var selected = new ArrayList<CalendarModels.Interval>();
		var ids = new HashSet<UUID>();
		for (var item : draft.items()) {
			var issues = new ArrayList<Issue>();
			List<AgentModels.Citation> citations = List.of();
			if (!ids.add(item.id())) issue(issues, item, "DUPLICATE_PLAN_ITEM", "任务编号必须唯一。");
			if (item.recommendationIndex() != null) {
				if (item.recommendationIndex() < 0 || item.recommendationIndex() >= report.recommendations().size()) {
					issue(issues, item, "INVALID_PLAN_SOURCE", "任务引用的建议不属于这份复盘。");
				} else citations = report.recommendations().get(item.recommendationIndex()).citations();
			}
			if (item.durationMinutes() == null || item.durationMinutes() < 1 || item.durationMinutes() > 240) {
				issue(issues, item, "INVALID_DURATION", "预计时长须为 1 至 240 分钟。");
			}
			if (item.deadlineAt() == null) issue(issues, item, "MISSING_DEADLINE", "请明确准备截止时间。");
			if (!calendar.settings().timeZoneConfirmed()) issue(issues, item, "TIME_ZONE_NOT_CONFIRMED", "请先确认日历时区。");
			var windows = calendar.availability().stream().filter(window -> window.status() == CalendarModels.Status.SCHEDULED)
				.map(window -> new CalendarModels.Interval(window.startsAt(), window.endsAt())).toList();
			if (windows.isEmpty()) issue(issues, item, "MISSING_AVAILABILITY", "缺少明确可用窗口；空日历不代表全天有空。");
			try { ReminderRules.settings(item.reminderMinutes()); }
			catch (AppException invalid) { issue(issues, item, invalid.code(), invalid.getMessage()); }
			if (item.slot() == null) {
				issue(issues, item, "NO_AVAILABLE_SLOT", "没有符合时长、期限和固定事件约束的安排，请修改条件或补充可用时间。");
			} else {
				try {
					var slot = item.slot();
					var interval = CalendarRules.interval(slot.startsAt(), slot.endsAt(), slot.timeZone());
					if (interval.start().isBefore(input.calendarFrom()) || interval.end().isAfter(input.calendarTo())) {
						issue(issues, item, "OUTSIDE_INPUT_RANGE", "安排必须位于本次分析明确选择的时间范围内。");
					}
					if (!interval.start().isAfter(now)) issue(issues, item, "PLAN_SLOT_EXPIRED", "安排开始时间已过，请明确修改草稿。");
					if (item.durationMinutes() != null && !Duration.between(interval.start(), interval.end()).equals(Duration.ofMinutes(item.durationMinutes()))) {
						issue(issues, item, "DURATION_MISMATCH", "安排必须完整容纳预计时长。");
					}
					CalendarRules.deadline(interval, item.deadlineAt(), slot.timeZone());
					if (item.deadlineAt() != null && item.deadlineAt().toInstant().isAfter(input.calendarTo())) {
						issue(issues, item, "OUTSIDE_INPUT_RANGE", "截止时间不能超出本次分析范围。");
					}
					if (!CalendarRules.covered(interval, windows)) issue(issues, item, "OUTSIDE_AVAILABILITY", "安排须完整位于明确可用窗口内。");
					if (calendar.events().stream().filter(event -> event.status() == CalendarModels.Status.SCHEDULED)
							.anyMatch(event -> CalendarRules.overlaps(interval, new CalendarModels.Interval(event.startsAt(), event.endsAt())))
							|| selected.stream().anyMatch(other -> CalendarRules.overlaps(interval, other))) {
						issue(issues, item, "CALENDAR_CONFLICT", "安排与固定事件或本草稿的另一任务重叠。");
					}
					selected.add(interval);
				} catch (AppException invalid) { issue(issues, item, invalid.code(), invalid.getMessage()); }
			}
			result.add(new Assessment(item.id(), List.copyOf(citations), List.copyOf(issues)));
		}
		return List.copyOf(result);
	}

	public void executable(List<Assessment> assessments) {
		if (assessments.isEmpty() || assessments.stream().anyMatch(value -> !value.issues().isEmpty())) {
			throw ApprovalPolicy.conflict("PLAN_NOT_SCHEDULABLE");
		}
	}

	private static void issue(List<Issue> issues, Item item, String code, String message) {
		issues.add(new Issue(item.id(), code, message));
	}
}
