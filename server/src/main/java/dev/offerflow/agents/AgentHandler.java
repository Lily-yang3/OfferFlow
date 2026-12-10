package dev.offerflow.agents;

import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.providers.*;

public final class AgentHandler implements JobWorker.Handler {
	private static final Logger log = LoggerFactory.getLogger(AgentHandler.class);
	private final AgentService agents;
	private final AgentTools tools;
	private final AgentModel model;
	private final UsageBudgetService usage;
	private final JsonMapper json;
	public AgentHandler(AgentService agents, AgentTools tools, AgentModel model, UsageBudgetService usage, JsonMapper json) {
		this.agents = agents; this.tools = tools; this.model = model; this.usage = usage; this.json = json;
	}

	@Override public String execute(JobModels.Lease lease) {
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			agents.start(lease);
			while (true) {
				var next = agents.next(lease);
				if (next.outcome() != null) return json.writeValueAsString(next.outcome());
				var prepared = agents.prepare(lease, next.parentId(), next.toolIndex());
				if (next.model()) invokeModel(lease, prepared, executor);
				else invokeTool(lease, prepared, executor);
			}
		} catch (AgentFailure failure) {
			throw failed(lease, failure);
		} catch (UsageBudgetService.CapacityUnavailable limited) {
			throw failed(lease, new AgentFailure(Problem.CONCURRENCY_LIMIT));
		} catch (ParsingFailure failure) {
			throw failed(lease, new AgentFailure(failure.problem() == ParsingModels.Problem.PRICE_UNKNOWN
				? Problem.PRICE_UNKNOWN : Problem.BUDGET_EXCEEDED));
		} catch (AppException unavailable) {
			if ("REAL_PROVIDER_DISABLED".equals(unavailable.code()) || UsageBudgetService.RECONCILIATION_REQUIRED.equals(unavailable.code())) {
				throw failed(lease, new AgentFailure(Problem.PROVIDER_DISABLED));
			}
			if (unavailable.status().value() != 404 && unavailable.status().value() != 409) throw unavailable;
			throw failed(lease, new AgentFailure(Problem.SOURCE_UNAVAILABLE));
		} finally {
			usage.release(lease);
		}
	}

	private void invokeModel(JobModels.Lease lease, Prepared prepared, ExecutorService executor) {
		ModelResponse response;
		var real = dev.offerflow.providers.ProviderChoice.review(prepared.run().modelVersion()).protocol();
		var call = real ? new ProviderCall(Math.min(OpenAiSettings.CALL_MILLIS, prepared.action().allowanceMillis()), () -> agents.fence(lease)) : null;
		try {
			response = bounded(executor, () -> real
				? model.request(prepared.context(), call)
				: model.request(prepared.context()), prepared.action().allowanceMillis());
		}
		catch (ProviderFailure failure) {
			var problem = providerProblem(failure);
			var usageProblem = switch (failure.problem()) {
				case RATE_LIMITED -> ParsingModels.Problem.RATE_LIMITED;
				case TIMEOUT_UNKNOWN -> ParsingModels.Problem.TIMEOUT_UNKNOWN;
				default -> ParsingModels.Problem.INVALID_RESPONSE;
			};
			var charged = real ? call.failureCharge(failure.chargedMicros()) : failure.chargedMicros();
			if (charged == null) usage.unknown(prepared.reservation(), usageProblem);
			else usage.settle(prepared.reservation(), charged, usageProblem);
			agents.checkpoint(lease, prepared.action().id(), null, "Protocol request did not produce an accepted response.", problem);
			throw new AgentFailure(problem);
		}
		catch (AgentFailure failure) {
			var charged = real ? call.failureCharge(null) : null;
			if (charged == null) usage.unknown(prepared.reservation(), ParsingModels.Problem.TIMEOUT_UNKNOWN);
			else usage.settle(prepared.reservation(), charged, ParsingModels.Problem.TIMEOUT_UNKNOWN);
			agents.checkpoint(lease, prepared.action().id(), null, charged == null
				? "Invocation ended with unknown usage." : "Invocation stopped before a billable request was sent.", failure.problem());
			throw failure;
		}
		if (response == null || (response.units() == null ? !real : response.units() < 0 || response.units() > prepared.reservation().maximumUnits())) {
			usage.unknown(prepared.reservation(), ParsingModels.Problem.INVALID_RESPONSE);
			agents.checkpoint(lease, prepared.action().id(), null, "Provider usage cannot be reconciled.", Problem.TIMEOUT_UNKNOWN);
			throw new AgentFailure(Problem.TIMEOUT_UNKNOWN);
		}
		Decision decision = null;
		Problem problem = null;
		try {
			if (response.content() == null || response.content().length() > 20_000) throw new AgentFailure(Problem.INVALID_STRUCTURE);
			decision = json.readValue(response.content(), Decision.class);
			AgentRules.decision(decision, prepared.run().modelVersion(), AgentRules.simulated(prepared.run(), json));
		} catch (JacksonException invalid) {
			problem = Problem.INVALID_STRUCTURE;
		} catch (AgentFailure invalid) {
			problem = invalid.problem();
		}
		if (response.units() == null) usage.unknown(prepared.reservation(),
			problem == null ? ParsingModels.Problem.USAGE_UNAVAILABLE : ParsingModels.Problem.INVALID_RESPONSE);
		else usage.settle(prepared.reservation(), response.units(), problem == null ? null : ParsingModels.Problem.INVALID_RESPONSE);
		var summary = problem == null ? decision.summary()
			: problem == Problem.INVALID_STRUCTURE && DmxApiSettings.REVIEW_VERSION.equals(prepared.run().modelVersion())
				? DmxApiReview.structureRejectionSummary(response.content(), json)
				: "Model response rejected; any structural repair uses the same remaining allowance.";
		var result = agents.checkpoint(lease, prepared.action().id(), problem == null ? json.writeValueAsString(decision) : null, summary,
			problem, problem == null ? response.providerState() : null);
		if (result != null && result != Problem.INVALID_STRUCTURE) throw new AgentFailure(result);
	}

	private void invokeTool(JobModels.Lease lease, Prepared prepared, ExecutorService executor) {
		String response;
		try { response = bounded(executor, () -> tools.execute(lease, prepared.action().id()), prepared.action().allowanceMillis()); }
		catch (AgentFailure failure) {
			agents.checkpoint(lease, prepared.action().id(), null, "Read-only tool request rejected or timed out.", failure.problem());
			throw failure;
		}
		var problem = agents.checkpoint(lease, prepared.action().id(), response,
			"Read-only result checkpointed: " + prepared.action().name(), null);
		if (problem != null) throw new AgentFailure(problem);
	}

	private static <T> T bounded(ExecutorService executor, Callable<T> operation, long millis) {
		var future = executor.submit(operation);
		try { return future.get(millis, TimeUnit.MILLISECONDS); }
		catch (TimeoutException timeout) {
			future.cancel(true);
			throw new AgentFailure(Problem.TIMEOUT_UNKNOWN);
		} catch (InterruptedException interrupted) {
			future.cancel(true); Thread.currentThread().interrupt();
			throw new AgentFailure(Problem.TIMEOUT_UNKNOWN);
		} catch (ExecutionException failed) {
			if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
			throw new IllegalStateException("Agent invocation failed", failed.getCause());
		}
	}
	private JobWorker.WorkFailure failed(JobModels.Lease lease, AgentFailure failure) {
		var current = agents.failure(lease, failure.problem());
		log.atWarn().addKeyValue("event", "agent_execution_stopped")
			.addKeyValue("error_code", failure.problem()).addKeyValue("current_lease", current)
			.log("No new review will be published by this execution");
		return new JobWorker.WorkFailure(failure.jobFailure());
	}
	private static Problem providerProblem(ProviderFailure failure) {
		return switch (failure.problem()) {
			case DISABLED -> Problem.PROVIDER_DISABLED;
			case INVALID_RESPONSE -> Problem.INVALID_STRUCTURE;
			case UNSUPPORTED_MEDIA -> Problem.UNSUPPORTED_CAPABILITY;
			default -> Problem.valueOf(failure.problem().name());
		};
	}
}
