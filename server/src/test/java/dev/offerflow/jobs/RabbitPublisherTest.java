package dev.offerflow.jobs;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import com.rabbitmq.client.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobModels.Envelope;
import dev.offerflow.jobs.OutboxDispatcher.Confirmation;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RabbitPublisherTest {
	private final ConnectionFactory factory = mock(ConnectionFactory.class);
	private final Connection connection = mock(Connection.class);
	private final Channel channel = mock(Channel.class);
	private final RabbitSettings settings = new RabbitSettings("localhost", 5672, "synthetic", "private-test-secret", "/", "jobs", "jobs", "jobs");
	private final JsonMapper json = JsonMapper.builder().build();
	private final Envelope event = new Envelope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 1, UUID.randomUUID());
	private final RabbitPublisher publisher = new RabbitPublisher(factory, settings, json);

	@BeforeEach void connect() throws Exception {
		when(factory.newConnection("offerflow-job-publisher")).thenReturn(connection);
		when(connection.createChannel()).thenReturn(channel);
	}

	@AfterEach void clear() { TransactionSynchronizationManager.clear(); Thread.interrupted(); }

	@Test
	void publicationIsPersistentMandatoryAndIdentifiesOnlyTheDurableEvent() throws Exception {
		when(channel.waitForConfirms(5000)).thenReturn(true);
		doAnswer(call -> {
			assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			AMQP.BasicProperties properties = call.getArgument(3);
			assertThat(properties.getDeliveryMode()).isEqualTo(2);
			assertThat(properties.getMessageId()).isEqualTo(event.eventId().toString());
			assertThat(properties.getCorrelationId()).isEqualTo(event.requestId().toString());
			byte[] body = call.getArgument(4);
			assertThat(json.readValue(body, Envelope.class)).isEqualTo(event);
			assertThat(new String(body, java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("private-test-secret", "owner", "content");
			return null;
		}).when(channel).basicPublish(eq("jobs"), eq("jobs"), eq(true), any(), any(byte[].class));
		assertThat(publisher.publish(event)).isEqualTo(Confirmation.CONFIRMED);
		var order = inOrder(channel);
		order.verify(channel).confirmSelect();
		order.verify(channel).addReturnListener(any(ReturnCallback.class));
		order.verify(channel).basicPublish(eq("jobs"), eq("jobs"), eq(true), any(), any(byte[].class));
		order.verify(channel).waitForConfirms(5000);
		verify(connection).abort(1000);
	}

	@Test
	void aMandatoryReturnCannotBeMistakenForSuccessfulDeliveryEvenWhenTheBrokerAcks() throws Exception {
		var listener = new AtomicReference<ReturnCallback>();
		when(channel.addReturnListener(any(ReturnCallback.class))).thenAnswer(call -> {
			listener.set(call.getArgument(0)); return null;
		});
		doAnswer(call -> {
			listener.get().handle(new Return(312, "NO_ROUTE", "jobs", "jobs", call.getArgument(3), call.getArgument(4)));
			return null;
		}).when(channel).basicPublish(anyString(), anyString(), eq(true), any(), any(byte[].class));
		when(channel.waitForConfirms(5000)).thenReturn(true);
		assertThat(publisher.publish(event)).isEqualTo(Confirmation.UNROUTABLE);
	}

	@Test
	void nackAndUnknownConfirmationRemainFailuresAndConnectionsAreAlwaysClosed() throws Exception {
		when(channel.waitForConfirms(5000)).thenReturn(false).thenThrow(new TimeoutException("injected confirm loss"));
		assertThat(publisher.publish(event)).isEqualTo(Confirmation.NACKED);
		assertThat(publisher.publish(event)).isEqualTo(Confirmation.UNKNOWN);
		verify(factory, times(2)).newConnection("offerflow-job-publisher");
		verify(connection, times(2)).abort(1000);
	}

	@Test
	void connectionFailureAndInterruptionDoNotProduceConfirmationOrHiddenRetries() throws Exception {
		when(factory.newConnection("offerflow-job-publisher")).thenThrow(new IOException("injected connection failure")).thenReturn(connection);
		assertThat(publisher.publish(event)).isEqualTo(Confirmation.UNKNOWN);
		when(channel.waitForConfirms(5000)).thenThrow(new InterruptedException("injected interrupt"));
		assertThat(publisher.publish(event)).isEqualTo(Confirmation.UNKNOWN);
		assertThat(Thread.currentThread().isInterrupted()).isTrue();
		verify(factory, times(2)).newConnection("offerflow-job-publisher");
	}

	@Test
	void brokerIoIsRejectedInsideABusinessTransaction() {
		TransactionSynchronizationManager.setActualTransactionActive(true);
		assertThatThrownBy(() -> publisher.publish(event)).isInstanceOf(IllegalStateException.class);
		verifyNoInteractions(factory);
	}
}
