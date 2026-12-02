package dev.offerflow.jobs;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class JobWorkerTest {
	private final JobService jobs = mock(JobService.class);
	private final UUID worker = UUID.randomUUID();
	private final Envelope event = new Envelope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 1, UUID.randomUUID());
	private final Lease lease = new Lease(event, worker, 1, "probe", "{\"synthetic\":\"private-input\"}", List.of());
	private final JsonMapper json = JsonMapper.builder().build();

	@AfterEach void clearContext() { MDC.clear(); TransactionSynchronizationManager.clear(); }

	@Test
	void executionRunsOutsideTheTransactionAndRestoresCallerTraceContext() {
		MDC.put("request_id", "outer");
		MDC.put("sentinel", "retained");
		when(jobs.claim(event, worker)).thenReturn(new Claim(ClaimStatus.ACQUIRED, lease));
		when(jobs.complete(lease, "{\"ok\":true}")).thenReturn(FinishStatus.COMMITTED);
		var runner = runner(context -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			assertThat(MDC.get("request_id")).isEqualTo(event.requestId().toString());
			assertThat(MDC.get("job_id")).isEqualTo(event.jobId().toString());
			assertThat(MDC.get("step_id")).isEqualTo(event.stepId().toString());
			assertThat(MDC.get("event_id")).isEqualTo(event.eventId().toString());
			assertThat(context.input()).isEqualTo(lease.input());
			return "{\"ok\":true}";
		});
		assertThat(runner.process(event)).isEqualTo(new JobWorker.Receipt(ClaimStatus.ACQUIRED, FinishStatus.COMMITTED, null));
		assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(Map.of("request_id", "outer", "sentinel", "retained"));
	}

	@Test
	void duplicateDeliveryDoesNotRunAHandlerOrCommitASecondResult() {
		MDC.put("request_id", "outer");
		when(jobs.claim(event, worker)).thenReturn(new Claim(ClaimStatus.DUPLICATE, null));
		var result = runner(context -> { throw new AssertionError("A duplicate must not execute"); }).process(event);
		assertThat(result.claim()).isEqualTo(ClaimStatus.DUPLICATE);
		assertThat(result.persistence()).isNull();
		assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(Map.of("request_id", "outer"));
		verify(jobs).claim(event, worker);
		verifyNoMoreInteractions(jobs);
	}

	@Test
	void declaredFailureAndInvalidOutputArePersistedAsFailuresNotSuccesses() {
		when(jobs.claim(event, worker)).thenReturn(new Claim(ClaimStatus.ACQUIRED, lease));
		when(jobs.fail(lease, Failure.TRANSIENT_FAILURE)).thenReturn(FinishStatus.COMMITTED);
		when(jobs.fail(lease, Failure.INVALID_RESULT)).thenReturn(FinishStatus.COMMITTED);
		var transientFailure = runner(context -> { throw new JobWorker.WorkFailure(Failure.TRANSIENT_FAILURE); }).process(event);
		assertThat(transientFailure.failure()).isEqualTo(Failure.TRANSIENT_FAILURE);
		var invalid = runner(context -> "not JSON").process(event);
		assertThat(invalid.failure()).isEqualTo(Failure.INVALID_RESULT);
		verify(jobs).fail(lease, Failure.TRANSIENT_FAILURE);
		verify(jobs).fail(lease, Failure.INVALID_RESULT);
		verify(jobs, never()).complete(any(), any());
	}

	@Test
	void fencingRejectionIsNotReportedAsACommittedResult() {
		when(jobs.claim(event, worker)).thenReturn(new Claim(ClaimStatus.ACQUIRED, lease));
		when(jobs.complete(lease, "{}")).thenReturn(FinishStatus.STALE);
		assertThat(runner(context -> "{}").process(event).persistence()).isEqualTo(FinishStatus.STALE);
	}

	@Test
	void unexpectedHandlerFailurePropagatesForDurableLeaseRecoveryAndRestoresTrace() {
		MDC.put("request_id", "outer");
		when(jobs.claim(event, worker)).thenReturn(new Claim(ClaimStatus.ACQUIRED, lease));
		var crash = new IllegalStateException("synthetic-private-exception-marker");
		var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(JobWorker.class);
		var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>() {
			@Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
				event.prepareForDeferredProcessing();
				super.append(event);
			}
		};
		events.start();
		logger.addAppender(events);
		try {
			assertThatThrownBy(() -> runner(context -> { throw crash; }).process(event)).isSameAs(crash);
			assertThat(events.list).singleElement().satisfies(logged -> {
				assertThat(logged.getMDCPropertyMap()).containsEntry("event_id", event.eventId().toString());
				assertThat(logged.getFormattedMessage()).doesNotContain(crash.getMessage());
				assertThat(logged.getThrowableProxy()).isNull();
			});
		} finally { logger.detachAppender(events); events.stop(); }
		assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(Map.of("request_id", "outer"));
		verify(jobs, never()).complete(any(), any());
		verify(jobs, never()).fail(any(), any());
	}

	@Test
	void anAmbientTransactionIsRejectedBeforeClaimingWork() {
		TransactionSynchronizationManager.setActualTransactionActive(true);
		assertThatThrownBy(() -> runner(context -> "{}").process(event)).isInstanceOf(IllegalStateException.class);
		verifyNoInteractions(jobs);
	}

	@Test
	void anExplicitEmptyRegistryFailsUnsupportedWorkInsteadOfPretendingToProcessIt() {
		when(jobs.claim(event, worker)).thenReturn(new Claim(ClaimStatus.ACQUIRED, lease));
		when(jobs.fail(lease, Failure.UNSUPPORTED_STEP)).thenReturn(FinishStatus.COMMITTED);
		var result = new JobWorker(jobs, Map.of(), worker, json).process(event);
		assertThat(result.failure()).isEqualTo(Failure.UNSUPPORTED_STEP);
		assertThat(result.persistence()).isEqualTo(FinishStatus.COMMITTED);
		verify(jobs, never()).complete(any(), any());
	}

	private JobWorker runner(JobWorker.Handler handler) {
		return new JobWorker(jobs, Map.of("probe", handler), worker, json);
	}
}
