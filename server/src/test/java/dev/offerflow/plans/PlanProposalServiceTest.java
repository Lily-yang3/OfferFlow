package dev.offerflow.plans;

import java.time.*;
import java.util.*;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import dev.offerflow.agents.AgentModels;
import dev.offerflow.agents.AgentRules;
import dev.offerflow.calendar.CalendarModels.*;
import dev.offerflow.learning.LearningModels;
import dev.offerflow.plans.PlanModels.*;
import static org.assertj.core.api.Assertions.*;

class PlanProposalServiceTest {
	private static final Instant START = Instant.parse("2026-12-04T09:00:00Z");
	private final PlanProposalService proposals = new PlanProposalService();
	private final AgentModels.Report report = new AgentModels.Report(1, "demo-agent-v1", true, List.of(), List.of(),
		List.of(new AgentModels.Statement("Synthetic recommendation", List.of())), List.of(), List.of());
	private final AgentModels.InputRequest input = new AgentModels.InputRequest("Synthetic", 0L, 0L, 1, List.of(), false, false, START, START.plusSeconds(86400));

	@Test void validReportLeadingWhitespaceCannotProduceABlankFormalTaskTitle() {
		var citation = new AgentModels.Citation(UUID.randomUUID(), UUID.randomUUID());
		var titlePrefix = "Practice ".repeat(17) + "design";
		var recommendation = new AgentModels.Statement(" ".repeat(160) + titlePrefix + "\uD83D\uDE80 extra practice\t\n", List.of(citation));
		var context = new AgentModels.Statement("Synthetic cited context", List.of(citation));
		var validReport = new AgentModels.Report(1, AgentRules.VERSION, true, List.of(context), List.of(context),
			List.of(recommendation), List.of(), List.of(citation));
		assertThatCode(() -> AgentRules.report(validReport)).doesNotThrowAnyException();

		var calendar = calendar(List.of(window(0, 120)), List.of());
		var draft = proposals.propose(validReport, parameters(30, 120), calendar, START.minusSeconds(1));
		var item = draft.items().getFirst();
		assertThat(proposals.assess(draft, validReport, input, calendar, START.minusSeconds(1))).singleElement().satisfies(assessment -> {
			assertThat(assessment.issues()).isEmpty();
			assertThat(assessment.sources()).containsExactly(citation);
		});
		assertThat(item.reason()).isEqualTo(recommendation.text());
		assertThat(draft.report()).isSameAs(validReport);
		try (var factory = Validation.buildDefaultValidatorFactory()) {
			assertThat(factory.getValidator().validate(new LearningModels.TaskInput(item.title(), item.notes(), null, null))).isEmpty();
		}
		assertThat(item.title()).isEqualTo(titlePrefix);
	}

	@Test void conf003EmptyCalendarProducesAnExplainedUnscheduledDraftRatherThanAllDayAvailability() {
		var calendar = calendar(List.of(), List.of());
		var draft = proposals.propose(report, parameters(30, 120), calendar, START.minusSeconds(1));
		assertThat(draft.items()).hasSize(1);
		assertThat(draft.items().getFirst().slot()).isNull();
		assertThat(draft.items().getFirst().reason()).isEqualTo(report.recommendations().getFirst().text());
		assertThat(issues(draft, calendar)).contains("MISSING_AVAILABILITY", "NO_AVAILABLE_SLOT");
		assertThat(calendar.events()).isEmpty();
		assertThat(calendar.settings().revision()).isEqualTo(4);
		rejects(draft, calendar);
	}

	@ParameterizedTest @ValueSource(ints = {-1, 0, 241})
	void conf006InvalidDurationsProduceNoCandidateAndExplainTheRejectedCondition(int minutes) {
		var calendar = calendar(List.of(window(0, 120)), List.of());
		var draft = proposals.propose(report, parameters(minutes, 120), calendar, START.minusSeconds(1));
		assertThat(draft.items().getFirst().slot()).isNull();
		assertThat(issues(draft, calendar)).contains("INVALID_DURATION", "NO_AVAILABLE_SLOT");
		assertThat(calendar.events()).isEmpty();
		rejects(draft, calendar);
	}

	@Test void conf006ShortWindowsAndDeadlinesDoNotProduceUnexecutableArrangements() {
		for (var calendar : List.of(calendar(List.of(window(0, 29)), List.of()), calendar(List.of(window(60, 120)), List.of()))) {
			var draft = proposals.propose(report, parameters(30, 65), calendar, START.minusSeconds(1));
			assertThat(draft.items().getFirst().slot()).isNull();
			assertThat(issues(draft, calendar)).contains("NO_AVAILABLE_SLOT");
			assertThat(calendar.events()).isEmpty();
			rejects(draft, calendar);
		}
		var calendar = calendar(List.of(window(0, 120)), List.of());
		var draft = proposals.propose(report, parameters(30, 120), calendar, START.minusSeconds(1));
		var item = draft.items().getFirst();
		var late = new Item(item.id(), item.title(), item.notes(), item.reason(), 0, 30, offset(20), item.slot(), List.of());
		var afterDeadline = new Draft(List.of(late), draft.assumptions(), report);
		assertThat(issues(afterDeadline, calendar)).contains("AFTER_DEADLINE");
		rejects(afterDeadline, calendar);
		var tooLong = new Item(item.id(), item.title(), item.notes(), item.reason(), 0, 60, offset(120), item.slot(), List.of());
		var insufficientSlot = new Draft(List.of(tooLong), draft.assumptions(), report);
		assertThat(issues(insufficientSlot, calendar)).contains("DURATION_MISMATCH");
		rejects(insufficientSlot, calendar);
	}

	@Test void proposalsRespectFixedEventsAdjacentWindowsOtherTasksAndExactDeadlineWithoutMutatingInputs() {
		var fixed = new Event(UUID.randomUUID(), "Fixed", Kind.INTERVIEW, Status.SCHEDULED, START, START.plusSeconds(1800),
			"UTC", null, null, null, null, 0, START, START, null);
		var calendar = calendar(List.of(window(0, 45), window(45, 120)), List.of(fixed));
		var two = new AgentModels.Report(1, "demo-agent-v1", true, List.of(), List.of(),
			Collections.nCopies(2, report.recommendations().getFirst()), List.of(), List.of());
		var draft = proposals.propose(two, parameters(30, 90), calendar, START.minusSeconds(1));
		assertThat(draft.items()).extracting(item -> item.slot().startsAt()).containsExactly(offset(30), offset(60));
		assertThat(draft.items().getLast().slot().endsAt()).isEqualTo(offset(90));
		assertThat(proposals.assess(draft, two, input, calendar, START.minusSeconds(1))).allSatisfy(item -> assertThat(item.issues()).isEmpty());
		assertThat(calendar.events()).containsExactly(fixed);
		assertThat(calendar.settings().revision()).isEqualTo(4);
		var overlapping = new Item(UUID.randomUUID(), "Other", null, "Manual reason", null, 30, offset(90), draft.items().getFirst().slot(), List.of());
		var collision = new Draft(List.of(draft.items().getFirst(), overlapping), draft.assumptions(), two);
		assertThat(issues(collision, calendar)).contains("CALENDAR_CONFLICT");
	}

	@Test void editableDraftStillExplainsMissingTimezoneAndRejectsDstGapAndUnsupportedReminders() {
		var calendar = new CalendarView(new Settings(4, "America/New_York", false), List.of(), List.of(window(0, 120)));
		var draft = proposals.propose(report, parameters(30, 120), calendar, START.minusSeconds(1));
		assertThat(draft.items().getFirst().slot()).isNull();
		assertThat(issues(draft, calendar)).contains("TIME_ZONE_NOT_CONFIRMED");
		var item = new Item(UUID.randomUUID(), "DST", null, "Manual reason", null, 30, null,
			new Slot(OffsetDateTime.parse("2027-03-14T02:15:00-05:00"), OffsetDateTime.parse("2027-03-14T03:45:00-04:00"),
				"America/New_York"), List.of(5));
		assertThat(issues(new Draft(List.of(item), List.of(), report), calendar))
			.contains("INVALID_LOCAL_TIME", "INVALID_REMINDER_OFFSETS", "MISSING_DEADLINE");
	}

	private List<String> issues(Draft draft, CalendarView calendar) {
		return proposals.assess(draft, draft.report(), input, calendar, START.minusSeconds(1)).stream()
			.flatMap(item -> item.issues().stream()).map(Issue::code).toList();
	}
	private void rejects(Draft draft, CalendarView calendar) {
		assertThatThrownBy(() -> proposals.executable(proposals.assess(draft, draft.report(), input, calendar, START.minusSeconds(1))))
			.isInstanceOfSatisfying(dev.offerflow.common.AppException.class, error -> assertThat(error.code()).isEqualTo("PLAN_NOT_SCHEDULABLE"));
	}
	private CalendarView calendar(List<Window> windows, List<Event> events) { return new CalendarView(new Settings(4, "UTC", true), events, windows); }
	private PlanProposalService.Parameters parameters(int minutes, int deadline) {
		return new PlanProposalService.Parameters(START, START.plusSeconds(86400), minutes, START.plusSeconds(deadline * 60L));
	}
	private Window window(int from, int to) {
		return new Window(UUID.randomUUID(), "Explicit", START.plusSeconds(from * 60L), START.plusSeconds(to * 60L),
			"UTC", Status.SCHEDULED, 0, START, START);
	}
	private OffsetDateTime offset(int minutes) { return START.plusSeconds(minutes * 60L).atOffset(ZoneOffset.UTC); }
}
