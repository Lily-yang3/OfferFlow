package dev.offerflow.agents;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.calendar.*;
import dev.offerflow.common.AppException;
import dev.offerflow.evidence.*;
import dev.offerflow.jobs.*;
import dev.offerflow.learning.*;
import dev.offerflow.agents.AgentModels.*;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class AgentTools {
	private final AgentMapper mapper;
	private final JobMapper jobs;
	private final AgentSources sources;
	private final EvidenceService evidence;
	private final CalendarService calendar;
	private final LearningService learning;
	private final JsonMapper json;
	public AgentTools(AgentMapper mapper, JobMapper jobs, AgentSources sources, EvidenceService evidence,
			CalendarService calendar, LearningService learning, JsonMapper json) {
		this.mapper = mapper; this.jobs = jobs; this.sources = sources; this.evidence = evidence;
		this.calendar = calendar; this.learning = learning; this.json = json;
	}
	public record SearchHit(UUID evidenceId, UUID revisionId, UUID assetId, String text, boolean simulated) {}
	public record SearchResult(List<SearchHit> items, int totalMatches, boolean truncated) {}
	public record Candidate(Instant startsAt, Instant endsAt, String timeZone, long calendarRevision, boolean formal) {}
	public record Proposals(List<Candidate> candidates, String status, boolean formal) {}
	private record Range(Instant from, Instant to) {}
	private record SlotArgs(Instant from, Instant to, int durationMinutes, Instant deadline) {}

	public String execute(JobModels.Lease lease, UUID actionId) {
		var job = jobs.workerJob(lease.event().jobId());
		if (job == null || !AgentService.STEP.equals(job.operation()) || !lease.event().equals(jobs.envelope(lease.event().eventId()))) {
			throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		}
		var execution = mapper.byJob(job.ownerId(), job.id());
		var action = mapper.action(job.ownerId(), actionId);
		var step = jobs.steps(job.ownerId(), job.id()).stream().filter(item -> item.id().equals(lease.event().stepId())).findFirst().orElseThrow();
		if (execution == null || action == null || action.kind() != Kind.TOOL || action.state() != ActionState.STARTED
				|| !execution.id().equals(action.executionId()) || action.generation() != lease.generation()
				|| !action.workerId().equals(lease.workerId())
				|| !JobRules.current(lease, job, step, jobs.input(job.ownerId(), job.inputSnapshotId()), jobs.now())) {
			throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		}
		var run = mapper.row(job.ownerId(), execution.runId());
		if (run.cancelledAt() != null || run.executionSequence() != execution.sequence()) throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		var input = mapper.input(job.ownerId(), execution.inputId());
		AgentSources.current(sources.status(run, input));
		var arguments = json.readTree(action.requestJson());
		Object result;
		try {
			result = switch (action.name()) {
				case "get_case_context" -> {
					fields(arguments, Set.of());
					yield sources.context(run, input);
				}
				case "search_evidence" -> search(run, input, arguments);
				case "get_evidence_detail" -> {
					fields(arguments, Set.of("evidence_id", "revision_id"));
					yield sources.citation(run, input, new Citation(uuid(arguments, "evidence_id"), uuid(arguments, "revision_id")));
				}
				case "get_calendar" -> {
					fields(arguments, Set.of("from", "to"));
					var range = json.treeToValue(arguments, Range.class);
					checkRange(input, range.from(), range.to());
					yield calendar.list(run.ownerId(), range.from(), range.to());
				}
				case "propose_slots" -> {
					fields(arguments, Set.of("from", "to", "duration_minutes", "deadline"));
					var args = json.treeToValue(arguments, SlotArgs.class);
					checkRange(input, args.from(), args.to());
					if (args.durationMinutes() < 1 || args.durationMinutes() > 240 || args.deadline() == null
							|| args.deadline().isAfter(args.to()) || !args.deadline().isAfter(args.from())) badArguments();
					yield propose(calendar.list(run.ownerId(), args.from(), args.to()), args.from(), args.deadline(), args.durationMinutes());
				}
				case "get_learning_history" -> {
					fields(arguments, Set.of("limit"));
					var limit = integer(arguments, "limit", 1, 5);
					var tasks = learning.tasks(run.ownerId(), null, run.applicationId(), null, null, null, limit);
					var completions = new LinkedHashMap<UUID, LearningModels.CompletionPage>();
					for (var task : tasks.items()) completions.put(task.id(), learning.completions(run.ownerId(), task.id(), null, 3));
					yield Map.of("tasks", tasks, "questions", learning.questions(run.ownerId(), run.applicationId(), null, null, limit),
						"completion_facts", completions, "formal_write_permitted", false);
				}
				case "inspect_image" -> throw new AgentFailure(Problem.UNSUPPORTED_CAPABILITY);
				default -> throw new AgentFailure(Problem.TOOL_NOT_ALLOWED);
			};
		} catch (JacksonException | IllegalArgumentException invalid) {
			throw new AgentFailure(Problem.INVALID_TOOL_ARGUMENTS);
		} catch (AppException invalid) {
			if (invalid.status().is4xxClientError()) throw new AgentFailure(
				invalid.status().value() == 404 ? Problem.INVALID_CITATION : Problem.INVALID_TOOL_ARGUMENTS);
			throw invalid;
		}
		var serialized = json.writeValueAsString(result);
		if (serialized.length() > 65_000) throw new AgentFailure(Problem.INVALID_STRUCTURE);
		return serialized;
	}

	private SearchResult search(Row run, InputRow input, JsonNode arguments) {
		fields(arguments, Set.of("query", "per_source"));
		if (!arguments.get("query").isTextual() || arguments.get("query").asString().length() > 200) badArguments();
		var query = arguments.get("query").asString().toLowerCase(Locale.ROOT);
		var limit = integer(arguments, "per_source", 1, 3);
		var result = new ArrayList<SearchHit>();
		int total = 0;
		for (var source : mapper.sources(run.ownerId(), input.id())) {
			if (source.revisionId() == null) continue;
			var document = evidence.revision(run.ownerId(), source.assetId(), source.revisionId());
			if (!document.revision().current()) throw new AgentFailure(Problem.SOURCE_OUTDATED);
			var matches = document.items().stream().filter(item -> !item.unrecognized() && item.text().toLowerCase(Locale.ROOT).contains(query)).toList();
			total += matches.size();
			for (var item : matches.stream().limit(limit).toList()) {
				result.add(new SearchHit(item.id(), source.revisionId(), source.assetId(), item.text(), document.revision().simulated()));
			}
		}
		return new SearchResult(List.copyOf(result), total, total > result.size());
	}

	public static Proposals propose(CalendarModels.CalendarView view, Instant from, Instant deadline, int minutes) {
		if (!view.settings().timeZoneConfirmed()) return new Proposals(List.of(), "TIME_ZONE_NOT_CONFIRMED", false);
		var windows = view.availability().stream().filter(window -> window.status() == CalendarModels.Status.SCHEDULED)
			.map(window -> new CalendarModels.Interval(window.startsAt(), window.endsAt())).sorted(Comparator.comparing(CalendarModels.Interval::start)).toList();
		var merged = new ArrayList<CalendarModels.Interval>();
		for (var window : windows) {
			if (merged.isEmpty() || merged.getLast().end().isBefore(window.start())) merged.add(window);
			else {
				var previous = merged.removeLast();
				merged.add(new CalendarModels.Interval(previous.start(), previous.end().isAfter(window.end()) ? previous.end() : window.end()));
			}
		}
		var events = view.events().stream().filter(event -> event.status() == CalendarModels.Status.SCHEDULED)
			.map(event -> new CalendarModels.Interval(event.startsAt(), event.endsAt())).sorted(Comparator.comparing(CalendarModels.Interval::start)).toList();
		var results = new ArrayList<Candidate>();
		for (var window : merged) {
			var start = window.start().isAfter(from) ? window.start() : from;
			var end = window.end().isBefore(deadline) ? window.end() : deadline;
			while (!start.plus(Duration.ofMinutes(minutes)).isAfter(end) && results.size() < 5) {
				var interval = new CalendarModels.Interval(start, start.plus(Duration.ofMinutes(minutes)));
				var collision = events.stream().filter(event -> CalendarRules.overlaps(event, interval)).findFirst();
				if (collision.isPresent()) { start = collision.get().end(); continue; }
				if (!CalendarRules.covered(interval, windows)) throw new IllegalStateException("Proposed slot is not covered by availability");
				CalendarRules.deadline(interval, deadline.atZone(CalendarRules.zone(view.settings().timeZone())).toOffsetDateTime(), view.settings().timeZone());
				results.add(new Candidate(start, interval.end(), view.settings().timeZone(), view.settings().revision(), false));
				start = interval.end();
			}
			if (results.size() == 5) break;
		}
		return new Proposals(List.copyOf(results), results.isEmpty() ? "NO_AVAILABLE_SLOT" : "CANDIDATES_ONLY", false);
	}

	private void checkRange(InputRow input, Instant from, Instant to) {
		CalendarRules.queryRange(from, to);
		var request = sources.request(input);
		if (from.isBefore(request.calendarFrom()) || to.isAfter(request.calendarTo())) badArguments();
	}
	private static void fields(JsonNode node, Set<String> expected) {
		if (node == null || !node.isObject() || node.size() != expected.size()
				|| node.properties().stream().anyMatch(entry -> !expected.contains(entry.getKey()))) badArguments();
	}
	private static int integer(JsonNode node, String field, int min, int max) {
		var value = node.get(field);
		if (value == null || !value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max) badArguments();
		return value.intValue();
	}
	private static UUID uuid(JsonNode node, String field) {
		var value = node.get(field);
		if (value == null || !value.isTextual()) badArguments();
		var id = UUID.fromString(value.asString());
		if (!id.toString().equalsIgnoreCase(value.asString())) badArguments();
		return id;
	}
	private static void badArguments() { throw new AgentFailure(Problem.INVALID_TOOL_ARGUMENTS); }
}
