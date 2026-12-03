package dev.offerflow.providers;

public final class ProviderCall {
	private final Runnable fence;
	private final long deadline;
	private volatile boolean cancelled;
	private boolean billableStarted;
	public ProviderCall(Runnable fence) { this(OpenAiSettings.CALL_MILLIS, fence); }
	public ProviderCall(long millis, Runnable fence) {
		if (fence == null || millis < 1 || millis > OpenAiSettings.CALL_MILLIS) throw new IllegalArgumentException("Invalid provider call bound");
		this.fence = fence;
		this.deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis);
	}
	public long remainingMillis() {
		if (cancelled || Thread.currentThread().isInterrupted()) throw new ProviderFailure(ProviderFailure.Problem.TIMEOUT_UNKNOWN);
		long nanos = deadline - System.nanoTime();
		if (nanos <= 0) throw new ProviderFailure(ProviderFailure.Problem.TIMEOUT_UNKNOWN);
		return Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(nanos));
	}
	public void check() { remainingMillis(); fence.run(); remainingMillis(); }
	synchronized void beginBillableRequest() {
		remainingMillis();
		if (billableStarted) throw new IllegalStateException("A provider action can send only one billable request");
		billableStarted = true;
	}
	public synchronized Long failureCharge(Long reported) {
		// Close the send gate before settling zero, including an outer timeout racing the invocation thread.
		cancelled = true;
		if (!billableStarted) return 0L;
		return reported;
	}
}
