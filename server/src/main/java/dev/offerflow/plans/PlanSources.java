package dev.offerflow.plans;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.agents.*;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.common.AppException;
import dev.offerflow.common.RequestHash;
import dev.offerflow.jobs.JobService;
import dev.offerflow.plans.PlanModels.*;

@Service
public class PlanSources {
	private final AgentMapper mapper;
	private final AgentService agents;
	private final AgentSources sources;
	private final CalendarService calendar;
	private final JobService jobs;
	private final JsonMapper json;
	public PlanSources(AgentMapper mapper, AgentService agents, AgentSources sources, CalendarService calendar, JobService jobs, JsonMapper json) {
		this.mapper = mapper; this.agents = agents; this.sources = sources; this.calendar = calendar; this.jobs = jobs; this.json = json;
	}
	public record Context(AgentModels.View analysis, AgentModels.InputRequest input, SourceSnapshot snapshot) {}

	@Transactional(propagation = Propagation.MANDATORY)
	public Context lock(UUID owner, UUID analysis) {
		var run = mapper.row(owner, analysis);
		if (run == null) throw AppException.notFound();
		sources.lockAssetsForPlan(run);
		calendar.lockForRelatedWrite(owner);
		var execution = mapper.current(owner, analysis);
		sources.lockCurrent(run, mapper.input(owner, execution.inputId()));
		jobs.lockForProjection(owner, execution.jobId());
		mapper.lock(owner, analysis);
		return read(owner, analysis);
	}

	public Context read(UUID owner, UUID analysis) {
		var view = agents.get(owner, analysis);
		return new Context(view, sources.request(view.input()),
			new SourceSnapshot(view.input().revision(), view.version(), mapper.sources(owner, view.input().id())));
	}

	public AgentModels.InputRequest originalInput(Row row) {
		var input = mapper.input(row.ownerId(), row.inputId());
		if (input == null || !input.runId().equals(row.analysisId())) throw AppException.notFound();
		return sources.request(input);
	}

	public List<String> outdated(Row plan, Context current) {
		var reasons = new ArrayList<>(current.analysis().outdatedReasons());
		if (!plan.inputId().equals(current.analysis().input().id())
				|| !plan.inputSha256().equals(current.analysis().input().contentSha256())) reasons.add("PLAN_INPUT_CHANGED");
		if (plan.analysisVersion() != current.analysis().version()
				|| !plan.sourcesSha256().equals(RequestHash.of(json, current.snapshot()))) reasons.add("PLAN_SOURCE_CHANGED");
		if (current.analysis().state() != AgentModels.State.COMPLETED || current.analysis().report() == null) reasons.add("ANALYSIS_NOT_COMPLETE");
		return List.copyOf(reasons);
	}

	public void current(Row plan, Context current) {
		var reasons = outdated(plan, current);
		if (reasons.contains("PLAN_INPUT_CHANGED")) throw ApprovalPolicy.conflict("PLAN_INPUT_CHANGED");
		if (!reasons.isEmpty()) throw ApprovalPolicy.conflict("PLAN_SOURCE_CHANGED");
	}

	public PlanProposalService.Parameters proposal(UUID owner, Context current, UUID actionId) {
		var action = mapper.action(owner, actionId);
		if (action == null || !action.runId().equals(current.analysis().id())) throw AppException.notFound();
		if (!action.inputId().equals(current.analysis().input().id())) throw ApprovalPolicy.conflict("PLAN_PROPOSAL_OUTDATED");
		if (action.kind() != AgentModels.Kind.TOOL || action.state() != AgentModels.ActionState.COMPLETED
				|| !action.name().equals("propose_slots") || action.requestJson() == null || action.responseJson() == null) {
			throw ApprovalPolicy.conflict("PLAN_PROPOSAL_INVALID");
		}
		var result = json.readValue(action.responseJson(), AgentTools.Proposals.class);
		if (result.formal() || result.candidates().stream().anyMatch(AgentTools.Candidate::formal)) {
			throw ApprovalPolicy.conflict("PLAN_PROPOSAL_INVALID");
		}
		var parameters = json.readValue(action.requestJson(), PlanProposalService.Parameters.class);
		if (parameters.from().isBefore(current.input().calendarFrom()) || parameters.to().isAfter(current.input().calendarTo())
				|| parameters.deadline() == null || parameters.deadline().isAfter(parameters.to())
				|| !parameters.deadline().isAfter(parameters.from()) || parameters.durationMinutes() < 1 || parameters.durationMinutes() > 240) {
			throw ApprovalPolicy.conflict("PLAN_PROPOSAL_INVALID");
		}
		return parameters;
	}
}
