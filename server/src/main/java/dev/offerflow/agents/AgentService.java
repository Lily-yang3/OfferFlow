package dev.offerflow.agents;

import java.time.Instant;
import java.util.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.validation.annotation.Validated;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.*;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.providers.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class AgentService {
	public static final String STEP = "agent.review";
	private static final Logger log = LoggerFactory.getLogger(AgentService.class);
	private final AgentMapper mapper;
	private final AgentSources sources;
	private final JobMapper jobMapper;
	private final JobService jobs;
	private final UsageBudgetService usage;
	private final UsageMapper usageMapper;
	private final IdempotencyMapper idempotency;
	private final AgentSettings settings;
	private final JsonMapper json;
	private final AnalysisEvents events;
	private final OpenAiSettings openai;
	private final OpenAiReview protocol;
	private final DmxApiSettings dmx;
	private final DmxApiReview dmxProtocol;
	public AgentService(AgentMapper mapper, AgentSources sources, JobMapper jobMapper, JobService jobs,
			UsageBudgetService usage, UsageMapper usageMapper, IdempotencyMapper idempotency, AgentSettings settings, JsonMapper json,
			AnalysisEvents events, OpenAiSettings openai, OpenAiReview protocol, DmxApiSettings dmx, DmxApiReview dmxProtocol) {
		this.mapper = mapper; this.sources = sources; this.jobMapper = jobMapper; this.jobs = jobs; this.usage = usage;
		this.usageMapper = usageMapper; this.idempotency = idempotency; this.settings = settings; this.json = json; this.events = events;
		this.openai = openai; this.protocol = protocol; this.dmx = dmx; this.dmxProtocol = dmxProtocol;
	}
	private record Command(UUID runId, Object input) {}
	private record Working(Row run, Execution execution, InputRow input, AgentSources.Status sources) {}
	public record Next(UUID parentId, Integer toolIndex, Outcome outcome) {
		public boolean model() { return parentId == null && outcome == null; }
	}

	public Capabilities capabilities() {
		var reconciliation = usage.usageReconciliationRequired();
		var enabled = openai.enabled() && !reconciliation;
		return new Capabilities(settings.demoEnabled(), enabled, true, "DETERMINISTIC_JAVA_STUB",
			AgentRules.VERSION, enabled, AgentRules.TOOLS, AgentRules.DEFAULTS,
			openai.mode().name(), OpenAiSettings.REVIEW_VERSION, OpenAiSettings.MAX_IMAGES, openai.consent(json), reconciliation,
			dmx.capability(DmxApiSettings.Channel.REVIEW, json, reconciliation));
	}

	public View create(@NotNull UUID owner, @NotNull UUID key, @NotNull @Valid Create request) {
		var provider = ProviderChoice.selected(request.provider());
		var version = provider.reviewVersion();
		if (AgentRules.VERSION.equals(version)) enabled(version);
		if (provider.protocol() && request.scenario() != Scenario.SUCCESS) {
			throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_PROVIDER_SCENARIO", "协议适配器不接受模拟故障情景。");
		}
		var id = UUID.randomUUID();
		var previous = reserve(owner, "CREATE_AGENT_REVIEW", key, request, id);
		if (!id.equals(previous)) return get(owner, previous);
		if (provider.protocol()) { enabled(version); requireConsent(version, request.providerConsent()); }
		var now = jobMapper.now();
		var quote = provider.protocol() ? json.writeValueAsString(reviewQuote(version)) : null;
		var run = new Row(id, owner, request.applicationId(), request.interviewId(), version, request.scenario(),
			0, 0, 0, 0, 0, 0, 0, 0, null, null, null, now, now, quote);
		var input = input(run, request.input());
		var selected = sources.capture(run, input.id(), request.input());
		mapper.insert(run);
		events.initialize(owner, id);
		mapper.insertInput(input);
		selected.forEach(mapper::insertSource);
		newExecution(run, input);
		return get(owner, id);
	}

	public View resume(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid Resume request) {
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "RESUME_AGENT_REVIEW", key, new Command(id, request), candidate);
		if (!candidate.equals(previous)) return get(owner, previous);
		var run = owned(owner, id);
		enabled(run.modelVersion());
		if (!ProviderChoice.acknowledged(ProviderChoice.review(run.modelVersion()),
				request.demoAcknowledged(), request.realAcknowledged(), request.providerConsent())) {
			throw new AppException(HttpStatus.BAD_REQUEST, "PROVIDER_ACKNOWLEDGEMENT_REQUIRED", "请明确确认当前任务所使用的处理方式。");
		}
		if (ProviderChoice.review(run.modelVersion()).protocol()) {
			requireConsent(run.modelVersion(), request.providerConsent());
			if (!request.providerConsent().policyId().equals(AgentRules.quote(run, json).priceVersion())) {
				throw new AppException(HttpStatus.CONFLICT, "PROVIDER_POLICY_CHANGED", "当前配置与该任务的固定策略不同；补充输入不能改变处理方式或报价。");
			}
		}
		sources.readable(run);
		var input = input(run, request.input());
		var selected = sources.capture(run, input.id(), request.input());
		var execution = mapper.current(owner, id);
		var job = jobs.lockForProjection(owner, execution.jobId());
		run = mapper.lock(owner, id);
		if (run.version() != request.version()) throw AppException.conflict();
		var outcome = outcome(execution, job);
		if (run.cancelledAt() != null || outcome == null || outcome.kind() != DecisionKind.WAIT) throw conflict("AGENT_NOT_WAITING");
		var old = mapper.input(owner, execution.inputId());
		if (old.contentSha256().equals(input.contentSha256())) throw conflict("AGENT_INPUT_UNCHANGED");
		canSpend(run);
		mapper.insertInput(input);
		selected.forEach(mapper::insertSource);
		newExecution(run, input);
		changed(idempotency.bindReservedResult(owner, "RESUME_AGENT_REVIEW", key, candidate, id));
		return get(owner, id);
	}

	public View retry(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid VersionInput request) {
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "RETRY_AGENT_REVIEW", key, new Command(id, request), candidate);
		if (!candidate.equals(previous)) return get(owner, previous);
		var run = owned(owner, id);
		if (ProviderChoice.review(run.modelVersion()).protocol()) usage.requireProtocolUsage();
		var execution = mapper.current(owner, id);
		var input = mapper.input(owner, execution.inputId());
		if (!sources.lockCurrent(run, input).outdated().isEmpty()) {
			throw new AppException(HttpStatus.CONFLICT, "AGENT_SOURCE_OUTDATED",
				"Selected evidence or case context changed. Reload and explicitly select current sources.");
		}
		var job = jobs.lockForProjection(owner, execution.jobId());
		run = mapper.lock(owner, id);
		if (run.version() != request.version()) throw AppException.conflict();
		if (!hasTerminalCheckpoint(mapper.actions(owner, id), input.id())) canSpend(run);
		if (!job.inputAvailable()) throw conflict("AGENT_INPUT_UNAVAILABLE");
		if (job.failedDispatch() != null) {
			jobs.retryDispatch(owner, job.id(), job.failedDispatch().id(), job.version());
			changed(mapper.problem(owner, id, null, jobMapper.now()));
			events.record(owner, id, AnalysisEvents.Phase.RUN_CHANGED);
		} else {
			if (job.state() != JobModels.JobState.FAILED && job.state() != JobModels.JobState.CANCELLED) throw conflict("AGENT_NOT_RETRYABLE");
			if (job.state() == JobModels.JobState.FAILED && run.problem() != null && !retryableProblem(run.problem())) throw conflict("AGENT_NOT_RETRYABLE");
			newExecution(run, input);
		}
		changed(idempotency.bindReservedResult(owner, "RETRY_AGENT_REVIEW", key, candidate, id));
		return get(owner, id);
	}

	public View cancel(@NotNull UUID owner, @NotNull UUID id, @NotNull @Valid VersionInput request) {
		var run = owned(owner, id);
		sources.readable(run);
		var execution = mapper.current(owner, id);
		var job = jobs.lockForProjection(owner, execution.jobId());
		run = mapper.lock(owner, id);
		if (run.version() != request.version()) throw AppException.conflict();
		if (run.cancelledAt() != null) return get(owner, id);
		var result = outcome(execution, job);
		if (job.state() == JobModels.JobState.COMPLETED && (result == null || result.kind() != DecisionKind.WAIT)) {
			throw conflict("AGENT_TERMINAL");
		}
		if (!JobRules.terminal(job.state())) jobs.cancel(owner, job.id(), job.version());
		changed(mapper.cancel(owner, id, jobMapper.now()));
		events.record(owner, id, AnalysisEvents.Phase.RUN_CANCELLED);
		return get(owner, id);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public View get(@NotNull UUID owner, @NotNull UUID id) {
		var run = owned(owner, id);
		sources.readable(run);
		var execution = mapper.current(owner, id);
		var input = mapper.input(owner, execution.inputId());
		var status = sources.status(run, input);
		var job = jobs.get(owner, execution.jobId());
		var outcome = outcome(execution, job);
		var state = run.cancelledAt() != null ? State.CANCELLED : !job.inputAvailable() ? State.EXPIRED
			: outcome != null && outcome.kind() == DecisionKind.WAIT ? State.WAITING_INPUT : State.valueOf(job.state().name());
		var problem = !job.inputAvailable() ? Problem.INPUT_UNAVAILABLE
			: job.failedDispatch() != null ? Problem.DISPATCH_FAILED : run.problem();
		if (problem == null && state == State.FAILED) problem = Problem.EXECUTION_FAILED;
		if (problem == null && state == State.EXPIRED) problem = Problem.SOURCE_OUTDATED;
		var quote = AgentRules.quote(run, json);
		var summary = usage.agentSummary(owner, id, quote);
		var capacity = summary.calls() < AgentRules.MODEL_LIMIT && summary.remainingMicros() >= Math.multiplyExact(quote.unitPriceMicros(), quote.maximumUnits())
			&& run.activeMillis() + run.heldMillis() < AgentRules.ACTIVE_LIMIT;
		var actions = mapper.actions(owner, id);
		var retryable = (capacity || hasTerminalCheckpoint(actions, input.id())) && job.inputAvailable() && status.outdated().isEmpty()
			&& (job.failedDispatch() != null || state == State.CANCELLED || (state == State.FAILED && retryableProblem(problem)));
		var actionViews = actions.stream().map(this::actionView).toList();
		var lostTime = actions.stream().filter(action -> action.state() == ActionState.STARTED && effectiveState(action) == ActionState.UNKNOWN)
			.mapToLong(Action::allowanceMillis).sum();
		return new View(id, run.applicationId(), run.interviewId(), run.version(), events.cursor(owner, id), state, run.modelVersion(), quote.simulated(), run.scenario(),
			input, job, problem, outcome == null ? null : outcome.report(),
			outcome == null ? status.missing() : outcome.missingInformation(), !status.outdated().isEmpty(), status.outdated(),
			summary, new Activity(run.toolCalls(), run.activeMillis() - run.unknownMillis(), run.heldMillis() - lostTime, run.unknownMillis() + lostTime),
			AgentRules.DEFAULTS, actionViews, retryable, capacity && state == State.WAITING_INPUT);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Page<View> list(UUID owner, UUID application, UUID interview, String cursor, int limit) {
		sources.scope(owner, application, interview);
		var page = ListQuery.page(mapper.list(owner, application, interview, PageCursor.decode(cursor), limit + 1),
			limit, row -> new PageCursor(row.createdAt(), row.id()));
		return new Page<>(page.items().stream().map(row -> get(owner, row.id())).toList(), page.nextCursor());
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public List<HistoryItem> history(UUID owner, UUID id) {
		var run = owned(owner, id);
		sources.readable(run);
		return mapper.executions(owner, id).stream().map(execution -> {
			var job = jobs.get(owner, execution.jobId());
			var input = mapper.input(owner, execution.inputId());
			var status = sources.status(run, input);
			return new HistoryItem(execution.id(), execution.sequence(), input, job, outcome(execution, job),
				!status.outdated().isEmpty() || input.revision() != run.inputRevision(), status.outdated());
		}).toList();
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public ActionDetail action(UUID owner, UUID id, UUID actionId) {
		var run = owned(owner, id);
		sources.readable(run);
		var action = mapper.action(owner, actionId);
		if (action == null || !action.runId().equals(id)) throw AppException.notFound();
		var input = mapper.input(owner, action.inputId());
		var outdated = !sources.status(run, input).outdated().isEmpty() || input.revision() != run.inputRevision();
		return new ActionDetail(actionView(action), action.requestJson() == null ? null : json.readTree(action.requestJson()),
			action.responseJson() == null ? null : json.readTree(action.responseJson()), outdated);
	}

	public void start(@NotNull JobModels.Lease lease) {
		var work = lock(lease);
		if (AgentRules.VERSION.equals(work.run().modelVersion())) enabled(work.run().modelVersion());
		else if (ProviderChoice.review(work.run().modelVersion()).protocol()) usage.requireProtocolUsage();
		usage.acquire(work.run().ownerId(), lease);
		for (var action : mapper.actions(work.run().ownerId(), work.run().id())) {
			if (action.state() != ActionState.STARTED) continue;
			if (action.stepId().equals(lease.event().stepId()) && action.generation() == lease.generation()
					&& action.workerId().equals(lease.workerId())) throw new IllegalStateException("An action is already executing under this lease");
			var now = jobMapper.now();
			changed(mapper.finishAction(action, ActionState.UNKNOWN, null, "Interrupted action; its allowance remains charged.",
				Problem.EXECUTION_FAILED, action.allowanceMillis(), now, null));
			changed(mapper.account(action.ownerId(), action.runId(), action.allowanceMillis(), action.allowanceMillis(), action.allowanceMillis(), now));
			events.record(action.ownerId(), action.runId(), AnalysisEvents.Phase.ACTION_UNKNOWN);
		}
	}

	public Next next(@NotNull JobModels.Lease lease) {
		var work = lock(lease);
		var actions = inputActions(work);
		var last = actions.stream().filter(action -> action.kind() == Kind.MODEL).reduce((a, b) -> b).orElse(null);
		if (last == null || last.state() == ActionState.UNKNOWN) return new Next(null, null, null);
		if (last.state() == ActionState.REJECTED) {
			if (last.problem() != Problem.INVALID_STRUCTURE && last.problem() != Problem.TIMEOUT_UNKNOWN) throw new AgentFailure(last.problem());
			return new Next(null, null, null);
		}
		if (last.state() != ActionState.COMPLETED) throw new IllegalStateException("Unfinished model action");
		var decision = json.readValue(last.responseJson(), Decision.class);
		AgentRules.decision(decision, work.run().modelVersion(), AgentRules.simulated(work.run(), json));
		if (decision.kind() == DecisionKind.TOOLS) {
			for (var index = 0; index < decision.tools().size(); index++) {
				final int position = index;
				var tool = actions.stream().filter(action -> last.id().equals(action.parentId()) && Objects.equals(action.toolIndex(), position))
					.reduce((a, b) -> b).orElse(null);
				if (tool != null && tool.state() == ActionState.REJECTED) throw new AgentFailure(tool.problem());
				if (tool == null || tool.state() == ActionState.UNKNOWN) return new Next(last.id(), index, null);
				if (tool.state() != ActionState.COMPLETED) throw new IllegalStateException("Unfinished tool action");
			}
			return new Next(null, null, null);
		}
		if (decision.kind() == DecisionKind.CONTINUE) return new Next(null, null, null);
		if (decision.kind() == DecisionKind.REPORT) sources.validateReport(work.run(), work.input(), decision.report());
		else if (work.sources().missing().isEmpty() || !decision.missingInformation().equals(work.sources().missing())) {
			throw new AgentFailure(Problem.INVALID_STRUCTURE);
		}
		var outcome = new Outcome(work.run().id(), work.execution().id(), work.input().id(), last.id(),
			work.run().modelVersion(), AgentRules.simulated(work.run(), json), decision.kind(), decision.report(),
			decision.kind() == DecisionKind.WAIT ? work.sources().missing() : decision.report().missingInformation());
		if (json.writeValueAsString(outcome).length() > 20_000) throw new AgentFailure(Problem.INVALID_STRUCTURE);
		return new Next(null, null, outcome);
	}

	public Prepared prepare(@NotNull JobModels.Lease lease, UUID parent, Integer index) {
		var work = lock(lease);
		var run = work.run();
		var kind = parent == null ? Kind.MODEL : Kind.TOOL;
		var quote = AgentRules.quote(run, json);
		var summary = usage.agentSummary(run.ownerId(), run.id(), quote);
		var allowance = AgentRules.allowance(run.activeMillis(), run.heldMillis(), kind, summary.calls(), run.toolCalls());
		String name = run.modelVersion();
		String arguments = json.writeValueAsString(Map.of("input_id", work.input().id(), "input_revision", work.input().revision(),
			"previous_action_ids", inputActions(work).stream().map(Action::id).toList()));
		UsageModels.Reservation reservation = null;
		if (kind == Kind.MODEL) {
			enabled(run.modelVersion());
			if (ProviderChoice.review(run.modelVersion()).protocol() && !quote.equals(reviewQuote(run.modelVersion()))) throw new AgentFailure(Problem.PRICE_UNKNOWN);
			reservation = usage.reserveAgent(run.ownerId(), run.id(), work.execution().jobId(), summary.calls() + 1,
				quote, lease);
		} else {
			var decisionAction = mapper.action(run.ownerId(), parent);
			if (decisionAction == null || !decisionAction.runId().equals(run.id()) || !decisionAction.inputId().equals(work.input().id())
					|| decisionAction.state() != ActionState.COMPLETED || decisionAction.kind() != Kind.MODEL) throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
			var decision = json.readValue(decisionAction.responseJson(), Decision.class);
			AgentRules.decision(decision, run.modelVersion(), quote.simulated());
			if (decision.kind() != DecisionKind.TOOLS || index == null || index < 0 || index >= decision.tools().size()) {
				throw new AgentFailure(Problem.INVALID_TOOL_ARGUMENTS);
			}
			if (inputActions(work).stream().anyMatch(action -> parent.equals(action.parentId()) && index.equals(action.toolIndex())
					&& action.state() != ActionState.UNKNOWN)) throw new IllegalStateException("Tool checkpoint cannot be repeated");
			name = decision.tools().get(index).name();
			arguments = json.writeValueAsString(decision.tools().get(index).arguments());
		}
		var now = jobMapper.now();
		var action = new Action(UUID.randomUUID(), run.ownerId(), run.id(), work.execution().id(), work.input().id(), run.actionSequence() + 1,
			kind, name, parent, index, lease.event().stepId(), lease.generation(), lease.workerId(),
			reservation == null ? null : reservation.id(), ActionState.STARTED, arguments, null, null, null, allowance, null, now, null, null);
		changed(mapper.reserveAction(run, kind == Kind.TOOL ? 1 : 0, allowance, now));
		mapper.insertAction(action);
		events.record(run.ownerId(), run.id(), kind == Kind.MODEL ? AnalysisEvents.Phase.MODEL_STARTED : AnalysisEvents.Phase.TOOL_STARTED);
		return new Prepared(run, work.execution(), work.input(), action, reservation,
			new ModelContext(run, sources.request(work.input()), mapper.sources(run.ownerId(), work.input().id()),
				work.sources().missing(), work.sources().limitations(), inputActions(work)));
	}

	public Problem checkpoint(@NotNull JobModels.Lease lease, @NotNull UUID actionId, String response, String summary, Problem problem) {
		return checkpoint(lease, actionId, response, summary, problem, null);
	}

	public Problem checkpoint(@NotNull JobModels.Lease lease, @NotNull UUID actionId, String response, String summary, Problem problem, String providerState) {
		var work = lock(lease);
		var action = mapper.action(work.run().ownerId(), actionId);
		if (action == null || !action.executionId().equals(work.execution().id()) || action.state() != ActionState.STARTED
				|| action.generation() != lease.generation() || !action.workerId().equals(lease.workerId())) {
			throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		}
		var suppliedProblem = problem;
		if (problem == null && action.kind() == Kind.MODEL) {
			try {
				settledModel(action);
				if (OpenAiSettings.REVIEW_VERSION.equals(work.run().modelVersion())) protocol.validateState(providerState, json.readValue(response, Decision.class));
				else if (DmxApiSettings.REVIEW_VERSION.equals(work.run().modelVersion())) dmxProtocol.validateState(providerState, json.readValue(response, Decision.class));
				else if (providerState != null) throw new AgentFailure(Problem.INVALID_STRUCTURE);
			} catch (AgentFailure invalid) { problem = invalid.problem(); }
			catch (JacksonException invalid) { problem = Problem.INVALID_STRUCTURE; }
		} else if (providerState != null) problem = Problem.INVALID_STRUCTURE;
		if (problem != null && (problem != suppliedProblem || providerState != null)) {
			response = null; providerState = null;
			summary = "Action rejected by the local result, accounting or protocol-state gate: " + problem;
		}
		var now = jobMapper.now();
		if (now.isAfter(action.startedAt().plusMillis(action.allowanceMillis()))) {
			problem = Problem.ACTIVE_TIME_LIMIT;
			response = null;
			providerState = null;
			summary = "Action exceeded its durably reserved active-time allowance.";
		}
		var elapsed = AgentRules.elapsed(action, now);
		changed(mapper.finishAction(action, problem == null ? ActionState.COMPLETED : ActionState.REJECTED,
			response, summary, problem, elapsed, now, providerState));
		changed(mapper.account(action.ownerId(), action.runId(), action.allowanceMillis(), elapsed, 0, now));
		events.record(action.ownerId(), action.runId(), AnalysisEvents.Phase.valueOf(
			action.kind().name() + (problem == null ? "_COMPLETED" : "_REJECTED")));
		return problem;
	}

	public void fence(@NotNull JobModels.Lease lease) {
		var work = lock(lease);
		if (ProviderChoice.review(work.run().modelVersion()).protocol()) usage.fenceProtocolUsage();
	}

	public boolean failure(@NotNull JobModels.Lease lease, Problem problem) {
		if (!jobs.renew(lease)) return false;
		var work = identity(lease);
		var run = mapper.lock(work.run().ownerId(), work.run().id());
		if (run.executionSequence() != work.execution().sequence() || run.cancelledAt() != null || run.redactedAt() != null) return false;
		changed(mapper.problem(run.ownerId(), run.id(), problem, jobMapper.now()));
		events.record(run.ownerId(), run.id(), AnalysisEvents.Phase.PROBLEM_RECORDED);
		return true;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public boolean publication(JobModels.JobRow job, String result) {
		if (!STEP.equals(job.operation())) return true;
		try {
			var execution = mapper.byJob(job.ownerId(), job.id());
			if (execution == null) return rejected(Problem.INPUT_UNAVAILABLE);
			var run = owned(job.ownerId(), execution.runId());
			var input = mapper.input(job.ownerId(), execution.inputId());
			var status = sources.lockCurrent(run, input);
			AgentSources.current(status);
			if (run.cancelledAt() != null || run.redactedAt() != null || execution.sequence() != run.executionSequence()) return rejected(Problem.INPUT_UNAVAILABLE);
			var proposal = json.readValue(result, Outcome.class);
			binding(execution, proposal, run);
			if (proposal.missingInformation() == null) return rejected(Problem.INVALID_STRUCTURE);
			var action = mapper.action(job.ownerId(), proposal.finalActionId());
			if (action == null || !action.inputId().equals(input.id()) || !action.runId().equals(run.id())
					|| action.kind() != Kind.MODEL || action.state() != ActionState.COMPLETED) return rejected(Problem.INVALID_STRUCTURE);
			var decision = json.readValue(action.responseJson(), Decision.class);
			settledModel(action);
			AgentRules.decision(decision, run.modelVersion(), AgentRules.simulated(run, json));
			if (decision.kind() != proposal.kind() || !Objects.equals(decision.report(), proposal.report())) return rejected(Problem.INVALID_STRUCTURE);
			if (proposal.kind() == DecisionKind.REPORT) {
				sources.validateReport(run, input, proposal.report());
				if (!proposal.missingInformation().equals(proposal.report().missingInformation())) return rejected(Problem.INVALID_STRUCTURE);
			} else if (proposal.kind() != DecisionKind.WAIT || status.missing().isEmpty()
					|| !status.missing().equals(proposal.missingInformation()) || !status.missing().equals(decision.missingInformation())) {
				return rejected(Problem.INVALID_STRUCTURE);
			}
			return true;
		} catch (AgentFailure rejected) {
			return rejected(rejected.problem());
		} catch (AppException rejected) {
			if (rejected.status() != HttpStatus.NOT_FOUND && rejected.status() != HttpStatus.CONFLICT) throw rejected;
			return rejected(Problem.SOURCE_UNAVAILABLE);
		} catch (JacksonException invalid) {
			return rejected(Problem.INVALID_STRUCTURE);
		}
	}

	private boolean rejected(Problem problem) {
		log.atWarn().addKeyValue("event", "agent_publication_rejected").addKeyValue("error_code", problem)
			.log("Agent proposal rejected; this completion must not publish a result");
		return false;
	}
	private Working identity(JobModels.Lease lease) {
		var job = jobMapper.workerJob(lease.event().jobId());
		if (job == null || !STEP.equals(job.operation()) || !STEP.equals(lease.stepName())
				|| !lease.event().equals(jobMapper.envelope(lease.event().eventId()))) throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		var execution = mapper.byJob(job.ownerId(), job.id());
		if (execution == null) throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		var run = owned(job.ownerId(), execution.runId());
		if (!run.modelVersion().equals(job.processorVersion())) throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		var input = mapper.input(job.ownerId(), execution.inputId());
		var snapshot = jobMapper.input(job.ownerId(), job.inputSnapshotId());
		if (run.redactedAt() != null || snapshot == null || !snapshot.available() || snapshot.content() == null) {
			throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		}
		var persisted = json.readValue(snapshot.content(), JobInput.class);
		if (!persisted.equals(new JobInput(run.id(), execution.id(), input.id(), input.revision()))) throw new IllegalStateException("Agent job input binding changed");
		return new Working(run, execution, input, null);
	}
	private Working lock(JobModels.Lease lease) {
		var work = identity(lease);
		var status = sources.lockCurrent(work.run(), work.input());
		AgentSources.current(status);
		if (!jobs.renew(lease)) throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		var run = mapper.lock(work.run().ownerId(), work.run().id());
		if (run.cancelledAt() != null || run.redactedAt() != null || run.executionSequence() != work.execution().sequence()) {
			throw new AgentFailure(Problem.INPUT_UNAVAILABLE);
		}
		return new Working(run, work.execution(), work.input(), status);
	}
	private List<Action> inputActions(Working work) {
		return mapper.actions(work.run().ownerId(), work.run().id()).stream().filter(action -> action.inputId().equals(work.input().id())).toList();
	}
	private boolean hasTerminalCheckpoint(List<Action> actions, UUID input) {
		var last = actions.stream().filter(action -> action.inputId().equals(input) && action.kind() == Kind.MODEL)
			.reduce((a, b) -> b).orElse(null);
		if (last == null || last.state() != ActionState.COMPLETED) return false;
		var decision = json.readValue(last.responseJson(), Decision.class);
		return decision.kind() == DecisionKind.REPORT || decision.kind() == DecisionKind.WAIT;
	}
	private void settledModel(Action action) {
		var reservation = usageMapper.row(action.ownerId(), action.reservationId());
		var run = owned(action.ownerId(), action.runId());
		var quote = AgentRules.quote(run, json);
		if (reservation == null || !action.runId().equals(reservation.agentRunId()) || !action.stepId().equals(reservation.stepId())
				|| action.generation() != reservation.generation() || !action.workerId().equals(reservation.workerId())
				|| !quote.currency().equals(reservation.currency()) || !quote.priceVersion().equals(reservation.priceVersion())
				|| quote.unitPriceMicros() != reservation.unitPriceMicros() || quote.maximumUnits() != reservation.maximumUnits()
				|| !(reservation.state() == UsageModels.State.SETTLED && reservation.problem() == null
					|| ProviderChoice.review(run.modelVersion()).protocol() && reservation.state() == UsageModels.State.UNKNOWN
						&& reservation.problem() == ParsingModels.Problem.USAGE_UNAVAILABLE)) {
			throw new AgentFailure(Problem.TIMEOUT_UNKNOWN);
		}
	}
	private ActionView actionView(Action action) {
		return new ActionView(action.id(), action.inputId(), action.sequence(), action.kind(), action.name(), effectiveState(action),
			action.summary(), action.problem(), action.reservationId(), action.elapsedMillis(), action.startedAt());
	}
	private static boolean retryableProblem(Problem problem) {
		return problem == Problem.EXECUTION_FAILED || problem == Problem.TIMEOUT_UNKNOWN || problem == Problem.CONCURRENCY_LIMIT || problem == Problem.RATE_LIMITED;
	}
	private ActionState effectiveState(Action action) {
		if (action.state() != ActionState.STARTED) return action.state();
		var execution = mapper.executions(action.ownerId(), action.runId()).stream()
			.filter(item -> item.id().equals(action.executionId())).findFirst().orElseThrow();
		var step = jobMapper.steps(action.ownerId(), execution.jobId()).getFirst();
		return step.state() == JobModels.StepState.RUNNING && step.generation() == action.generation()
			&& Objects.equals(step.workerId(), action.workerId()) && step.leaseUntil().isAfter(jobMapper.now()) ? ActionState.STARTED : ActionState.UNKNOWN;
	}
	private Outcome outcome(Execution execution, JobModels.JobView job) {
		if (job.state() != JobModels.JobState.COMPLETED || !job.inputAvailable()) return null;
		var run = owned(execution.ownerId(), execution.runId());
		var step = jobMapper.steps(execution.ownerId(), job.id()).getFirst();
		if (!STEP.equals(job.operation()) || !run.modelVersion().equals(job.processorVersion()) || job.steps().size() != 1
				|| step.state() != JobModels.StepState.COMPLETED) throw new IllegalStateException("Invalid agent completion checkpoint");
		var result = json.readValue(step.resultJson(), Outcome.class);
		binding(execution, result, run);
		if (result.kind() == DecisionKind.REPORT) AgentRules.report(result.report(), run.modelVersion(), AgentRules.simulated(run, json));
		else if (result.kind() != DecisionKind.WAIT || result.report() != null || result.missingInformation() == null || result.missingInformation().isEmpty()) {
			throw new IllegalStateException("Invalid waiting checkpoint");
		}
		return result;
	}
	private void binding(Execution execution, Outcome result, Row run) {
		if (result == null || !execution.runId().equals(result.runId()) || !execution.id().equals(result.executionId())
				|| !execution.inputId().equals(result.inputId()) || result.finalActionId() == null
				|| !run.modelVersion().equals(result.modelVersion()) || result.simulated() != AgentRules.simulated(run, json)) throw new AgentFailure(Problem.INVALID_STRUCTURE);
	}
	private InputRow input(Row run, InputRequest request) {
		return new InputRow(UUID.randomUUID(), run.ownerId(), run.id(), run.inputRevision() + 1,
			json.writeValueAsString(request), RequestHash.of(json, request), jobMapper.now());
	}
	private void newExecution(Row run, InputRow input) {
		var id = UUID.randomUUID();
		var job = jobs.submit(run.ownerId(), id, new JobModels.Spec(STEP, run.modelVersion(),
			json.writeValueAsString(new JobInput(run.id(), id, input.id(), input.revision())), List.of(STEP), 3));
		mapper.insertExecution(new Execution(id, run.ownerId(), run.id(), input.id(), run.executionSequence() + 1, job.id(), jobMapper.now()));
		changed(mapper.advance(run, input.revision(), jobMapper.now()));
		events.record(run.ownerId(), run.id(), AnalysisEvents.Phase.EXECUTION_QUEUED);
	}
	private void canSpend(Row run) {
		enabled(run.modelVersion());
		var quote = AgentRules.quote(run, json);
		if (ProviderChoice.review(run.modelVersion()).protocol() && !quote.equals(reviewQuote(run.modelVersion()))) throw conflict("PROVIDER_POLICY_CHANGED");
		var summary = usage.agentSummary(run.ownerId(), run.id(), quote);
		if (summary.calls() >= AgentRules.MODEL_LIMIT || summary.remainingMicros() < Math.multiplyExact(quote.unitPriceMicros(), quote.maximumUnits())
				|| run.activeMillis() + run.heldMillis() >= AgentRules.ACTIVE_LIMIT) throw conflict("AGENT_LIMIT_REACHED");
	}
	private Row owned(UUID owner, UUID id) {
		var row = mapper.row(owner, id); if (row == null) throw AppException.notFound(); return row;
	}
	private UUID reserve(UUID owner, String operation, UUID key, Object input, UUID candidate) {
		var hash = RequestHash.of(json, input);
		idempotency.reserve(owner, operation, key, hash, candidate, jobMapper.now());
		var existing = idempotency.replay(owner, operation, key);
		if (!hash.equals(existing.requestHash())) throw conflict("IDEMPOTENCY_CONFLICT");
		return existing.resultId();
	}
	private void enabled(String version) {
		var provider = ProviderChoice.review(version);
		if (provider.protocol()) {
			usage.requireProtocolUsage();
			if (!(provider == ProviderChoice.OPENAI ? openai.enabled() : dmx.ready(DmxApiSettings.Channel.REVIEW))) {
				throw new AppException(HttpStatus.SERVICE_UNAVAILABLE, "REAL_PROVIDER_DISABLED",
					"所选协议通道未启用或真实计费契约尚未确认；不会读取密钥、发送请求或退回模拟结果。");
			}
		} else if (!settings.demoEnabled()) {
			throw new AppException(HttpStatus.SERVICE_UNAVAILABLE, "DEMO_AGENT_DISABLED",
				"Deterministic agent simulation is disabled; no external model will be substituted.");
		}
	}
	private UsageModels.Quote reviewQuote(String version) {
		return switch (ProviderChoice.review(version)) {
			case OPENAI -> openai.reviewQuote(json);
			case DMXAPI -> dmx.reviewQuote(json);
			case LOCAL_ASR -> throw new IllegalStateException("Local speech recognition has no review quote");
			case DEMO -> throw new IllegalStateException("Demo has no protocol price policy");
		};
	}
	private void requireConsent(String version, ProviderConsent consent) {
		switch (ProviderChoice.review(version)) {
			case OPENAI -> openai.requireConsent(consent, json);
			case DMXAPI -> dmx.requireConsent(DmxApiSettings.Channel.REVIEW, consent, json);
			case LOCAL_ASR -> throw new IllegalStateException("Local speech recognition has no review consent");
			case DEMO -> throw new IllegalStateException("Demo has no protocol consent");
		}
	}
	private static AppException conflict(String code) { return new AppException(HttpStatus.CONFLICT, code, "Analysis state or shared allowance does not permit this operation."); }
	private static void changed(int count) { if (count != 1) throw new IllegalStateException("Agent write did not affect its fenced row"); }
}
