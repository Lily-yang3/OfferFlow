package dev.offerflow.jobs;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.jobs.JobModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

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

	@Test
	void retrySchedulingAndAdmissionStopAtTheAttemptLimit() {
		record Case(Failure failure, int attempt, Long delaySeconds) {}
		for (var example : List.of(new Case(Failure.TRANSIENT_FAILURE, 1, 1L),
				new Case(Failure.TRANSIENT_FAILURE, 2, 2L), new Case(Failure.TRANSIENT_FAILURE, 3, null),
				new Case(Failure.PERMANENT_FAILURE, 1, null), new Case(Failure.INVALID_RESULT, 1, null))) {
			var envelope = new Envelope(UUID.randomUUID(), jobId, stepId, inputId, 1, example.attempt(), event.requestId());
			var current = new Lease(envelope, worker, 3, "probe", "{}", List.of());
			var step = new Step(stepId, owner, jobId, 0, "probe", StepState.RUNNING, example.attempt(),
				3, 3, worker, NOW.plusSeconds(30), null, null, null, null, NOW);
			var mapper = mapper(envelope, step);
			when(mapper.fail(eq(step), any(), nullable(Instant.class), eq(example.failure()), eq(NOW))).thenReturn(1);
			when(mapper.state(eq(job), any(), eq(NOW))).thenReturn(1);
			var service = new JobService(mapper, mock(IdempotencyMapper.class), new JsonMapper());
			assertThat(service.fail(current, example.failure())).isEqualTo(FinishStatus.COMMITTED);
			var due = example.delaySeconds() == null ? null : NOW.plusSeconds(example.delaySeconds());
			verify(mapper).fail(step, due == null ? StepState.FAILED : StepState.RETRY_WAIT, due, example.failure(), NOW);
			verify(mapper).state(job, due == null ? JobState.FAILED : JobState.RETRY_WAIT, NOW);
			if (due == null) {
				verify(mapper, never()).enqueue(any(), any(), any(), any(), anyInt(), any(), any());
				verify(mapper).stopSteps(owner, jobId, StepState.CANCELLED, NOW);
			} else {
				verify(mapper).enqueue(any(UUID.class), eq(owner), eq(jobId), eq(stepId), eq(example.attempt() + 1), eq(due), eq(NOW));
				verify(mapper, never()).stopSteps(any(), any(), any(), any());
			}
			verify(mapper, never()).complete(any(), any(), any(), any());
		}
		var fourth = new Envelope(UUID.randomUUID(), jobId, stepId, inputId, 1, 4, event.requestId());
		var exhausted = new Step(stepId, owner, jobId, 0, "probe", StepState.RETRY_WAIT, 3, 3, 3,
			null, null, NOW, null, null, Failure.TRANSIENT_FAILURE, NOW);
		var mapper = mapper(fourth, exhausted);
		var waiting = new JobRow(jobId, owner, "probe", "v1", inputId, 1, "hash", JobState.RETRY_WAIT,
			1, event.requestId(), NOW, NOW);
		when(mapper.workerJob(jobId)).thenReturn(waiting);
		when(mapper.jobForUpdate(owner, jobId)).thenReturn(waiting);
		var service = new JobService(mapper, mock(IdempotencyMapper.class), new JsonMapper());
		assertThat(service.claim(fourth, worker)).isEqualTo(new Claim(ClaimStatus.STALE, null));
		verify(mapper, never()).claimStep(any(), any(), any(), any());
		verify(mapper, never()).enqueue(any(), any(), any(), any(), anyInt(), any(), any());
	}

	private JobMapper mapper(Envelope envelope, Step step) {
		var mapper = mock(JobMapper.class);
		when(mapper.envelope(envelope.eventId())).thenReturn(envelope);
		when(mapper.workerJob(jobId)).thenReturn(job);
		when(mapper.inputForUpdate(owner, inputId)).thenReturn(input);
		when(mapper.jobForUpdate(owner, jobId)).thenReturn(job);
		when(mapper.stepForUpdate(owner, jobId, stepId)).thenReturn(step);
		when(mapper.now()).thenReturn(NOW);
		return mapper;
	}

	private Step running(long generation, Instant until) {
		return new Step(stepId, owner, jobId, 0, "probe", StepState.RUNNING, 1, 2, generation, worker, until, null, null, null, null, NOW);
	}
}
