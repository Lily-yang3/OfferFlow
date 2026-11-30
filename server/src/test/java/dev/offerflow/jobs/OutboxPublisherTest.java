package dev.offerflow.jobs;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
	@AfterEach void clearTransaction() { TransactionSynchronizationManager.clear(); }

	@ParameterizedTest
	@EnumSource(value = Confirmation.class, names = {"UNKNOWN", "NACKED", "UNROUTABLE"})
	void unknownNackAndMandatoryReturnAreNeverTreatedAsConfirmed(Confirmation confirmation) {
		when(outbox.claim(event.eventId(), publisher)).thenReturn(publication);
		when(outbox.rejected(publication, PublishFailure.valueOf(confirmation.name()))).thenReturn(true);
		var dispatcher = new OutboxDispatcher(outbox, message -> {
			assertThat(message).isEqualTo(event);
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			return confirmation;
		}, publisher);
		assertThat(dispatcher.dispatch(event.eventId())).isEqualTo(Outcome.RETRY_OR_EXHAUSTED);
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
		when(outbox.claim(event.eventId(), publisher)).thenReturn(publication);
		var disconnected = new IllegalStateException("Synthetic transport crash");
		assertThatThrownBy(() -> new OutboxDispatcher(outbox, message -> { throw disconnected; }, publisher).dispatch(event.eventId())).isSameAs(disconnected);
		verify(outbox, never()).confirmed(any());
		verify(outbox, never()).rejected(any(), any());
	}
}
