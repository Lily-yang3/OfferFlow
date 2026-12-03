package dev.offerflow.plans;

import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.agents.AgentModels;
import dev.offerflow.agents.AgentRules;
import dev.offerflow.providers.ProviderChoice;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.common.*;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.plans.PlanModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class PlanService {
	private final PlanMapper mapper;
	private final PlanSources sources;
	private final PlanProposalService proposals;
	private final CalendarService calendar;
	private final IdempotencyMapper idempotency;
	private final JobMapper jobs;
	private final JsonMapper json;
	public PlanService(PlanMapper mapper, PlanSources sources, PlanProposalService proposals, CalendarService calendar,
			IdempotencyMapper idempotency, JobMapper jobs, JsonMapper json) {
		this.mapper = mapper; this.sources = sources; this.proposals = proposals; this.calendar = calendar;
		this.idempotency = idempotency; this.jobs = jobs; this.json = json;
	}
	private record Command(UUID planId, Object body) {}

	public View create(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid Create request) {
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "CREATE_PLAN", key, request, candidate);
		if (!candidate.equals(previous)) return get(owner, previous);
		var context = sources.lock(owner, request.analysisId());
		var analysis = context.analysis();
		if (!ProviderChoice.acknowledged(AgentRules.VERSION.equals(analysis.modelVersion()) ? ProviderChoice.DEMO : ProviderChoice.OPENAI,
				request.demoAcknowledged(), request.sourceAcknowledged())) throw ApprovalPolicy.conflict("SOURCE_ACKNOWLEDGEMENT_REQUIRED");
		if (!analysis.input().id().equals(request.inputId())) throw ApprovalPolicy.conflict("PLAN_INPUT_CHANGED");
		if (analysis.version() != request.analysisVersion()) throw ApprovalPolicy.conflict("PLAN_SOURCE_CHANGED");
		if (analysis.outdated()) throw ApprovalPolicy.conflict("PLAN_SOURCE_CHANGED");
		if (analysis.state() != AgentModels.State.COMPLETED || analysis.report() == null) throw ApprovalPolicy.conflict("ANALYSIS_NOT_COMPLETE");
		checkCalendar(owner, request.calendarRevision());
		var parameters = sources.proposal(owner, context, request.proposalActionId());
		var now = jobs.now();
		var draft = proposals.propose(analysis.report(), parameters,
			calendar.list(owner, context.input().calendarFrom(), context.input().calendarTo()), now);
		if (draft.items().isEmpty() || draft.items().size() > 10) throw ApprovalPolicy.conflict("PLAN_PROPOSAL_INVALID");
		var row = new Row(candidate, owner, analysis.id(), analysis.input().id(), request.proposalActionId(), analysis.version(),
			analysis.input().contentSha256(), RequestHash.of(json, context.snapshot()), json.writeValueAsString(context.snapshot()),
			request.calendarRevision(), RequestHash.of(json, draft.items()), json.writeValueAsString(draft), 0, State.DRAFT, null, now, now);
		mapper.insert(row);
		return get(owner, candidate);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public View get(UUID owner, UUID id) {
		var row = readable(owner, id);
		var context = sources.read(owner, row.analysisId());
		var input = sources.originalInput(row);
		var calendarView = calendar.list(owner, input.calendarFrom(), input.calendarTo());
		var draft = draft(row);
		var assessments = proposals.assess(draft, draft.report(), input, calendarView, jobs.now());
		var outdated = new ArrayList<>(sources.outdated(row, context));
		if (row.calendarRevision() != calendarView.settings().revision()) outdated.add("CALENDAR_REVISION_CONFLICT");
		return new View(id, row.analysisId(), row.proposalActionId(), row.revision(), row.state(), row.binding(), draft.items(),
			assessments, draft.assumptions(), draft.report().simulated(), java.util.List.copyOf(outdated),
			row.state() == State.DRAFT && outdated.isEmpty() && assessments.stream().allMatch(item -> item.issues().isEmpty()),
			row.createdAt(), row.updatedAt());
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Page<View> list(UUID owner, UUID analysis, String cursor, int limit) {
		sources.read(owner, analysis);
		var page = ListQuery.page(mapper.list(owner, analysis, PageCursor.decode(cursor), limit + 1), limit,
			row -> new PageCursor(row.createdAt(), row.id()));
		return new Page<>(page.items().stream().map(row -> get(owner, row.id())).toList(), page.nextCursor());
	}

	public View edit(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid Edit request) {
		var context = sources.lock(owner, readable(owner, id).analysisId());
		var row = locked(owner, id);
		checkRevision(row, request.revision());
		draftState(row);
		sources.current(row, context);
		checkCalendar(owner, request.calendarRevision());
		var previous = draft(row);
		var draft = new Draft(request.items(), previous.assumptions(), previous.report());
		changed(mapper.edit(row, json.writeValueAsString(draft), RequestHash.of(json, draft.items()), request.calendarRevision(), jobs.now()));
		mapper.invalidateConfirmations(owner, id, jobs.now());
		return get(owner, id);
	}

	public View reject(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid Revision request) {
		sources.lock(owner, readable(owner, id).analysisId());
		var row = locked(owner, id);
		checkRevision(row, request.revision());
		draftState(row);
		changed(mapper.state(row, State.REJECTED, jobs.now()));
		mapper.invalidateConfirmations(owner, id, jobs.now());
		return get(owner, id);
	}

	public ConfirmationView confirm(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid Confirm request) {
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "CONFIRM_PLAN", key, new Command(id, request), candidate);
		if (!candidate.equals(previous)) return confirmation(owner, id, previous);
		var context = sources.lock(owner, readable(owner, id).analysisId());
		var row = locked(owner, id);
		ApprovalPolicy.binding(row.binding(), request.binding());
		validateCurrent(row, context);
		var now = jobs.now();
		var confirmation = new Confirmation(candidate, owner, id, row.revision(), row.inputId(), row.inputSha256(), row.sourcesSha256(),
			row.calendarRevision(), row.actionsSha256(), now.plus(Duration.ofMinutes(10)), null, null, now);
		mapper.insertConfirmation(confirmation);
		return ApprovalPolicy.view(confirmation, now);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public ConfirmationView confirmation(UUID owner, UUID plan, UUID id) {
		var value = mapper.confirmation(owner, plan, id);
		if (value == null) throw AppException.notFound();
		var view = ApprovalPolicy.view(value, jobs.now());
		if (view.state() != ConfirmationState.ACTIVE) return view;
		var row = mapper.row(owner, plan);
		if (row == null) throw AppException.notFound();
		if (row.state() != State.DRAFT || !row.binding().equals(value.binding())
				|| row.calendarRevision() != calendar.settings(owner).revision()
				|| !sources.outdated(row, sources.read(owner, row.analysisId())).isEmpty()) {
			return new ConfirmationView(view.id(), view.planId(), view.binding(), ConfirmationState.INVALIDATED, view.expiresAt());
		}
		return view;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void validateCurrent(Row row, PlanSources.Context context) {
		draftState(row);
		sources.current(row, context);
		checkCalendar(row.ownerId(), row.calendarRevision());
		var input = sources.originalInput(row);
		var draft = draft(row);
		proposals.executable(proposals.assess(draft, draft.report(), input,
			calendar.list(row.ownerId(), input.calendarFrom(), input.calendarTo()), jobs.now()));
	}

	public Draft draft(Row row) {
		if (row.bodyJson() == null) throw AppException.notFound();
		var draft = json.readValue(row.bodyJson(), Draft.class);
		if (!row.actionsSha256().equals(RequestHash.of(json, draft.items()))) throw new IllegalStateException("Plan action digest changed");
		return draft;
	}
	private Row readable(UUID owner, UUID id) {
		var row = mapper.row(owner, id);
		if (row == null || row.state() == State.SOURCE_UNAVAILABLE || row.redactedAt() != null) throw AppException.notFound();
		return row;
	}
	private Row locked(UUID owner, UUID id) {
		var row = mapper.lock(owner, id); if (row == null) throw AppException.notFound(); return row;
	}
	private void checkCalendar(UUID owner, long revision) {
		if (calendar.settings(owner).revision() != revision) throw ApprovalPolicy.conflict("CALENDAR_REVISION_CONFLICT");
	}
	private static void checkRevision(Row row, long revision) {
		if (row.revision() != revision) throw ApprovalPolicy.conflict("PLAN_REVISION_CONFLICT");
	}
	private static void draftState(Row row) {
		if (row.state() == State.SOURCE_UNAVAILABLE) throw ApprovalPolicy.conflict("PLAN_SOURCE_UNAVAILABLE");
		if (row.state() != State.DRAFT) throw ApprovalPolicy.conflict("PLAN_NOT_DRAFT");
	}
	private UUID reserve(UUID owner, String operation, UUID key, Object input, UUID candidate) {
		var hash = RequestHash.of(json, input);
		idempotency.reserve(owner, operation, key, hash, candidate, jobs.now());
		var previous = idempotency.replay(owner, operation, key);
		if (!hash.equals(previous.requestHash())) throw ApprovalPolicy.conflict("IDEMPOTENCY_CONFLICT");
		return previous.resultId();
	}
	static void changed(int count) {
		if (count != 1) throw new IllegalStateException("Plan write lost its transaction fence");
	}
}
