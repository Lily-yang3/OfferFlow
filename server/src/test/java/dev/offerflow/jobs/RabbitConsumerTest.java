package dev.offerflow.jobs;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RabbitConsumerTest {
	private final Channel channel = mock(Channel.class);
	private final JobService jobs = mock(JobService.class);
	private final UUID workerId = UUID.randomUUID();
	private final Envelope event = new Envelope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 1, UUID.randomUUID());
	private final Lease lease = new Lease(event, workerId, 1, "probe", "{}", List.of());
	private final JsonMapper json = JsonMapper.builder().build();
	private final AtomicReference<Throwable> failure = new AtomicReference<>();
	private final Runnable readiness = mock(Runnable.class);
	private final RabbitConsumer consumer = new RabbitConsumer(channel,
		new JobWorker(jobs, Map.of("probe", input -> "{}"), workerId, json), jobs, json, failure::set, readiness);

	@AfterEach void clear() { MDC.clear(); }

	@Test
	void resultPersistencePrecedesAckAndCallbackTraceDoesNotLeak() throws Exception {
		MDC.put("sentinel", "outer");
		when(jobs.claim(event, workerId)).thenReturn(new Claim(ClaimStatus.ACQUIRED, lease));
		when(jobs.complete(lease, "{}")).thenReturn(FinishStatus.COMMITTED);
		doAnswer(call -> {
			assertThat(MDC.get("request_id")).isEqualTo(event.requestId().toString());
			assertThat(MDC.get("event_id")).isEqualTo(event.eventId().toString());
			return null;
		}).when(channel).basicAck(7, false);
		deliver();
		var order = inOrder(readiness, jobs, channel);
		order.verify(readiness).run();
		order.verify(jobs).claim(event, workerId);
		order.verify(jobs).complete(lease, "{}");
		order.verify(channel).basicAck(7, false);
		assertThat(failure.get()).isNull();
		assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(Map.of("sentinel", "outer"));
	}

	@Test
	void aClosedRecoveryGateDoesNotClaimRejectOrAcknowledgeAQueuedDelivery() {
		var blocked = new dev.offerflow.recovery.RecoveryJournal.Blocked();
		doThrow(blocked).when(readiness).run();
		deliver();
		assertThat(failure.get()).isSameAs(blocked);
		verifyNoInteractions(jobs, channel);
	}

	@Test
	void earlyDeliveryIsDurablyDeferredBeforeAckRatherThanImmediateBrokerRequeue() throws Exception {
		when(jobs.claim(event, workerId)).thenReturn(new Claim(ClaimStatus.NOT_READY, null));
		when(jobs.deferDelivery(event)).thenReturn(PublishState.PENDING);
		deliver();
		var order = inOrder(jobs, channel);
		order.verify(jobs).claim(event, workerId);
		order.verify(jobs).deferDelivery(event);
		order.verify(channel).basicAck(7, false);
		verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
	}

	@Test
	void databaseOrAckFailureLeavesTheDeliveryUnacknowledgedAndStopsTheRuntime() throws Exception {
		when(jobs.claim(event, workerId)).thenThrow(new DataAccessResourceFailureException("injected unavailable database"));
		deliver();
		assertThat(failure.get()).isInstanceOf(DataAccessResourceFailureException.class);
		verifyNoInteractions(channel);
		doReturn(new Claim(ClaimStatus.DUPLICATE, null)).when(jobs).claim(event, workerId);
		doThrow(new IOException("injected lost ack")).when(channel).basicAck(7, false);
		deliver();
		assertThat(failure.get()).isInstanceOf(IOException.class);
		verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
	}

	@Test
	void malformedAndForgedEventsAreRejectedWithoutRequeueOrTrustedPayloadLogging() throws Exception {
		consumer.handleDelivery("test", delivery(), properties(), new byte[] {'{'});
		verify(channel).basicReject(7, false);
		verifyNoInteractions(jobs);
		when(jobs.claim(event, workerId)).thenThrow(new AppException(HttpStatus.BAD_REQUEST, "INVALID_JOB_EVENT", "Invalid event"));
		deliver();
		verify(channel, times(2)).basicReject(7, false);
		verify(channel, never()).basicAck(anyLong(), anyBoolean());
		assertThat(failure.get()).isNull();
	}

	private void deliver() { consumer.handleDelivery("test", delivery(), properties(), json.writeValueAsBytes(event)); }
	private com.rabbitmq.client.Envelope delivery() { return new com.rabbitmq.client.Envelope(7, true, "jobs", "jobs"); }
	private AMQP.BasicProperties properties() {
		return new AMQP.BasicProperties.Builder().type(RabbitPublisher.MESSAGE_TYPE).contentType("application/json")
			.contentEncoding("utf-8").messageId(event.eventId().toString()).correlationId(event.requestId().toString()).build();
	}
}
