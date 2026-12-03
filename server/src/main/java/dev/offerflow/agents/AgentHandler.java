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
			if (unavailable.status().value() != 404 && unavailable.status().value() != 409) throw unavailable;
			throw failed(lease, new AgentFailure(Problem.SOURCE_UNAVAILABLE));
		} finally {
			usage.release(lease);
		}
	}

	private void invokeModel(JobModels.Lease lease, Prepared prepared, ExecutorService executor) {
		ModelResponse response;
		try { response = bounded(executor, () -> model.request(prepared.context()), prepared.action().allowanceMillis()); }
		catch (AgentFailure failure) {
			usage.unknown(prepared.reservation(), ParsingModels.Problem.TIMEOUT_UNKNOWN);
			agents.checkpoint(lease, prepared.action().id(), null, "Simulated invocation ended with unknown usage.", failure.problem());
			throw failure;
		}
		if (response == null || response.units() == null || response.units() < 0 || response.units() > prepared.reservation().maximumUnits()) {
			usage.unknown(prepared.reservation(), ParsingModels.Problem.INVALID_RESPONSE);
			agents.checkpoint(lease, prepared.action().id(), null, "Provider usage cannot be reconciled.", Problem.TIMEOUT_UNKNOWN);
			throw new AgentFailure(Problem.TIMEOUT_UNKNOWN);
		}
		Decision decision = null;
		Problem problem = null;
		try {
			if (response.content() == null || response.content().length() > 20_000) throw new AgentFailure(Problem.INVALID_STRUCTURE);
			decision = json.readValue(response.content(), Decision.class);
			AgentRules.decision(decision);
		} catch (JacksonException invalid) {
			problem = Problem.INVALID_STRUCTURE;
		} catch (AgentFailure invalid) {
			problem = invalid.problem();
		}
		usage.settle(prepared.reservation(), response.units(), problem == null ? null : ParsingModels.Problem.INVALID_RESPONSE);
		var result = agents.checkpoint(lease, prepared.action().id(), problem == null ? json.writeValueAsString(decision) : null,
			problem == null ? decision.summary() : "Model response rejected; any structural repair uses the same remaining allowance.", problem);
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
			throw new IllegalStateException("Local simulation failed", failed.getCause());
		}
	}
	private JobWorker.WorkFailure failed(JobModels.Lease lease, AgentFailure failure) {
		var current = agents.failure(lease, failure.problem());
		log.atWarn().addKeyValue("event", "agent_execution_stopped").addKeyValue("mode", "DEMO")
			.addKeyValue("error_code", failure.problem()).addKeyValue("current_lease", current)
			.log("No new review will be published by this execution");
		return new JobWorker.WorkFailure(failure.jobFailure());
	}
}
