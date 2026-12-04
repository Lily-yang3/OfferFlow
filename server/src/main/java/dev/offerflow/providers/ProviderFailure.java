package dev.offerflow.providers;

public final class ProviderFailure extends RuntimeException {
	private static final long serialVersionUID = 1L;
	public enum Problem {
		DISABLED, RATE_LIMITED, TIMEOUT_UNKNOWN, INVALID_RESPONSE, REFUSED, REJECTED,
		INPUT_TOO_LARGE, UNSUPPORTED_MEDIA, SOURCE_UNAVAILABLE, BUDGET_EXCEEDED, CREDENTIAL_UNAVAILABLE
	}
	private final Problem problem;
	private final Long chargedMicros;
	public ProviderFailure(Problem problem) { this(problem, null); }
	public ProviderFailure(Problem problem, Long chargedMicros) {
		super(problem.name());
		this.problem = problem; this.chargedMicros = chargedMicros;
	}
	public Problem problem() { return problem; }
	public Long chargedMicros() { return chargedMicros; }
}
