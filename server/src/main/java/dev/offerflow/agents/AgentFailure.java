package dev.offerflow.agents;

import dev.offerflow.jobs.JobModels;
import dev.offerflow.agents.AgentModels.Problem;

public final class AgentFailure extends RuntimeException {
	private static final long serialVersionUID = 1L;
	private final Problem problem;
	public AgentFailure(Problem problem) { super(problem.name()); this.problem = problem; }
	public Problem problem() { return problem; }
	public JobModels.Failure jobFailure() {
		return switch (problem) {
			case CONCURRENCY_LIMIT, TIMEOUT_UNKNOWN, RATE_LIMITED -> JobModels.Failure.TRANSIENT_FAILURE;
			case INVALID_STRUCTURE, INVALID_CITATION -> JobModels.Failure.INVALID_RESULT;
			default -> JobModels.Failure.PERMANENT_FAILURE;
		};
	}
}
