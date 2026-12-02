package dev.offerflow.parsing;

import dev.offerflow.jobs.JobModels;
import dev.offerflow.parsing.ParsingModels.Problem;

public final class ParsingFailure extends RuntimeException {
	private static final long serialVersionUID = 1L;
	private final Problem problem;
	public ParsingFailure(Problem problem) { super(problem.name()); this.problem = problem; }
	public Problem problem() { return problem; }
	public JobModels.Failure jobFailure() {
		return switch (problem) {
			case RATE_LIMITED, TIMEOUT_UNKNOWN -> JobModels.Failure.TRANSIENT_FAILURE;
			case INVALID_RESPONSE, MISSING_CHUNKS -> JobModels.Failure.INVALID_RESULT;
			default -> JobModels.Failure.PERMANENT_FAILURE;
		};
	}
}
