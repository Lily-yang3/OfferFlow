package dev.offerflow.jobs;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels.*;
import static org.assertj.core.api.Assertions.*;

class JobStateMachineTest {
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00.123456Z");
	private final UUID owner = UUID.randomUUID(), jobId = UUID.randomUUID(), stepId = UUID.randomUUID(), inputId = UUID.randomUUID(), worker = UUID.randomUUID();
	private final Envelope event = new Envelope(UUID.randomUUID(), jobId, stepId, inputId, 1, 1, UUID.randomUUID());
	private final Lease lease = new Lease(event, worker, 3, "probe", "{}", List.of());
	private final JobRow job = new JobRow(jobId, owner, "probe", "v1", inputId, 1, "hash", JobState.RUNNING, 1, event.requestId(), NOW, NOW);
	private final InputSnapshot input = new InputSnapshot(inputId, owner, 1, "{}", true);

	@Test
	void leaseDeadlineIsExclusiveAndNewGenerationOrInputRevisionFencesOldWorkers() {
		assertThat(JobRules.current(lease, job, running(3, NOW.plusNanos(1000)), input, NOW)).isTrue();
		assertThat(JobRules.current(lease, job, running(3, NOW), input, NOW)).isFalse();
		assertThat(JobRules.current(lease, job, running(3, NOW.minusNanos(1000)), input, NOW)).isFalse();
		assertThat(JobRules.current(lease, job, running(4, NOW.plusSeconds(30)), input, NOW)).isFalse();
		assertThat(JobRules.current(lease, job, running(3, NOW.plusSeconds(30)), new InputSnapshot(inputId, owner, 2, "{}", false), NOW)).isFalse();
		var impostor = new Lease(event, UUID.randomUUID(), 3, "probe", "{}", List.of());
		assertThat(JobRules.current(impostor, job, running(3, NOW.plusSeconds(30)), input, NOW)).isFalse();
	}

	@Test
	void malformedOrOversizedInputsAndDuplicateStagesAreNotAcceptedAsJobs() {
		var json = JsonMapper.builder().build();
		for (var invalid : List.of("", "[]", "\"text\"", "{", "{\"text\":\"" + "x".repeat(20000) + "\"}")) {
			assertThatThrownBy(() -> JobRules.object(invalid, json)).isInstanceOf(AppException.class)
				.extracting(error -> ((AppException) error).code()).isEqualTo("INVALID_JOB_CONTENT");
		}
		assertThatThrownBy(() -> JobRules.validate(new Spec("probe", "v1", "{}", List.of("same", "same"), 2), json))
			.isInstanceOf(AppException.class).extracting(error -> ((AppException) error).code()).isEqualTo("INVALID_JOB_STEPS");
	}

	@Test
	void backoffIsBoundedAndOnlyTransientFailuresCanConsumeAnotherAttempt() {
		assertThat(java.util.stream.IntStream.rangeClosed(1, 8).mapToLong(attempt -> JobRules.backoff(attempt).toSeconds()).toArray())
			.containsExactly(1, 2, 4, 8, 16, 32, 60, 60);
		assertThatThrownBy(() -> JobRules.backoff(0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> JobRules.backoff(9)).isInstanceOf(IllegalArgumentException.class);
		assertThat(JobRules.retryable(Failure.TRANSIENT_FAILURE)).isTrue();
		assertThat(JobRules.retryable(Failure.LEASE_EXPIRED)).isTrue();
		for (var failure : List.of(Failure.PERMANENT_FAILURE, Failure.INVALID_RESULT, Failure.UNSUPPORTED_STEP)) {
			assertThat(JobRules.retryable(failure)).isFalse();
		}
	}

	private Step running(long generation, Instant until) {
		return new Step(stepId, owner, jobId, 0, "probe", StepState.RUNNING, 1, 2, generation, worker, until, null, null, null, null, NOW);
	}
}
