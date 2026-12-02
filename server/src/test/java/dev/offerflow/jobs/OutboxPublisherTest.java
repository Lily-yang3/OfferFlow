package dev.offerflow.jobs;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import dev.offerflow.jobs.JobModels.*;
import dev.offerflow.jobs.OutboxDispatcher.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutboxPublisherTest {
	private final OutboxService outbox = mock(OutboxService.class);
	private final UUID publisher = UUID.randomUUID();
	private final Envelope event = new Envelope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 1, UUID.randomUUID());
	private final Publication publication = new Publication(event, publisher, 1);
	@AfterEach void clearContext() { MDC.clear(); TransactionSynchronizationManager.clear(); }

	@ParameterizedTest
	@EnumSource(value = Confirmation.class, names = {"UNKNOWN", "NACKED", "UNROUTABLE"})
	void unknownNackAndMandatoryReturnAreNeverTreatedAsConfirmed(Confirmation confirmation) {
		var caller = Map.of("request_id", "outer", "job_id", "outer-job", "sentinel", "retained");
		MDC.setContextMap(caller);
		when(outbox.claim(event.eventId(), publisher)).thenReturn(publication);
		when(outbox.rejected(publication, PublishFailure.valueOf(confirmation.name()))).thenReturn(true);
		var dispatcher = new OutboxDispatcher(outbox, message -> {
			assertThat(message).isEqualTo(event);
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			assertThat(MDC.get("request_id")).isEqualTo(event.requestId().toString());
			assertThat(MDC.get("job_id")).isEqualTo(event.jobId().toString());
			assertThat(MDC.get("step_id")).isEqualTo(event.stepId().toString());
			assertThat(MDC.get("event_id")).isEqualTo(event.eventId().toString());
			return confirmation;
		}, publisher);
		assertThat(dispatcher.dispatch(event.eventId())).isEqualTo(Outcome.RETRY_OR_EXHAUSTED);
		assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(caller);
		verify(outbox, never()).confirmed(any());
		verify(outbox).rejected(publication, PublishFailure.valueOf(confirmation.name()));
	}

	@Test
	void lateConfirmationIsExplicitlyStaleInsteadOfOverwritingANewerPublisher() {
		when(outbox.claim(event.eventId(), publisher)).thenReturn(publication);
		when(outbox.confirmed(publication)).thenReturn(false);
		assertThat(new OutboxDispatcher(outbox, message -> Confirmation.CONFIRMED, publisher).dispatch(event.eventId())).isEqualTo(Outcome.STALE);
	}

	@Test
	void noClaimMakesNoTransportCallAndAnAmbientTransactionIsRejected() {
		var transport = mock(Transport.class);
		var dispatcher = new OutboxDispatcher(outbox, transport, publisher);
		assertThat(dispatcher.dispatch(event.eventId())).isEqualTo(Outcome.NOT_CLAIMED);
		verifyNoInteractions(transport);
		reset(outbox);
		TransactionSynchronizationManager.setActualTransactionActive(true);
		assertThatThrownBy(() -> dispatcher.dispatch(event.eventId())).isInstanceOf(IllegalStateException.class);
		verifyNoInteractions(outbox, transport);
	}

	@Test
	void unexpectedTransportExceptionPropagatesWithoutInventingConfirmation() {
		MDC.put("request_id", "outer");
		when(outbox.claim(event.eventId(), publisher)).thenReturn(publication);
		var disconnected = new IllegalStateException("Synthetic transport crash");
		assertThatThrownBy(() -> new OutboxDispatcher(outbox, message -> { throw disconnected; }, publisher).dispatch(event.eventId())).isSameAs(disconnected);
		assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(Map.of("request_id", "outer"));
		verify(outbox, never()).confirmed(any());
		verify(outbox, never()).rejected(any(), any());
	}

	@ParameterizedTest
	@CsvSource({"9,16,PENDING,1", "15,16,PENDING,60", "16,16,FAILED,0", "17,24,PENDING,1"})
	void recoveredWindowsUseTheirOwnBackoffWithoutResettingCumulativeAttempts(int attempts, int limit, PublishState expected, long delay) {
		var mapper = mock(JobMapper.class);
		var now = Instant.parse("2026-01-01T00:00:00Z");
		var row = new OutboxRow(event.eventId(), UUID.randomUUID(), event.jobId(), event.stepId(), 1,
			PublishState.PUBLISHING, attempts, limit, attempts, publisher, now.plusSeconds(30), now, null);
		var due = expected == PublishState.PENDING ? now.plusSeconds(delay) : null;
		when(mapper.outboxForUpdate(event.eventId())).thenReturn(row);
		when(mapper.now()).thenReturn(now);
		when(mapper.envelope(event.eventId())).thenReturn(event);
		when(mapper.publicationState(row, expected, due, PublishFailure.UNKNOWN, now)).thenReturn(1);
		assertThat(new OutboxService(mapper).rejected(new Publication(event, publisher, attempts), PublishFailure.UNKNOWN)).isTrue();
		verify(mapper).publicationState(row, expected, due, PublishFailure.UNKNOWN, now);
		verify(mapper, never()).retryPublication(any(), anyInt(), any(), any());
	}

	@Test
	void aRecoveredBudgetAllowsTheNinthClaimButAnExpiredFinalLeaseDoesNotRearmItself() {
		var mapper = mock(JobMapper.class);
		var service = new OutboxService(mapper);
		var now = Instant.parse("2026-01-01T00:00:00Z");
		var ready = new OutboxRow(event.eventId(), UUID.randomUUID(), event.jobId(), event.stepId(), 1,
			PublishState.PENDING, 8, 16, 9, null, null, now, null);
		when(mapper.outboxForUpdate(event.eventId())).thenReturn(ready);
		when(mapper.now()).thenReturn(now);
		when(mapper.envelope(event.eventId())).thenReturn(event);
		when(mapper.claimPublication(ready, publisher, now.plusSeconds(30), now)).thenReturn(1);
		assertThat(service.claim(event.eventId(), publisher)).isEqualTo(new Publication(event, publisher, 10));

		var expired = new OutboxRow(event.eventId(), ready.ownerId(), event.jobId(), event.stepId(), 1,
			PublishState.PUBLISHING, 16, 16, 17, publisher, now.minusSeconds(1), now, null);
		when(mapper.outboxForUpdate(event.eventId())).thenReturn(expired);
		when(mapper.publicationState(expired, PublishState.FAILED, null, PublishFailure.LEASE_EXPIRED, now)).thenReturn(1);
		assertThat(service.claim(event.eventId(), UUID.randomUUID())).isNull();
		verify(mapper).publicationState(expired, PublishState.FAILED, null, PublishFailure.LEASE_EXPIRED, now);
		verify(mapper, never()).retryPublication(any(), anyInt(), any(), any());
	}
}
