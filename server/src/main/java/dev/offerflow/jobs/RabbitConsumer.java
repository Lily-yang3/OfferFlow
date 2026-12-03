package dev.offerflow.jobs;

import java.io.IOException;
import java.util.function.Consumer;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.DefaultConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels.*;

final class RabbitConsumer extends DefaultConsumer {
	private static final Logger log = LoggerFactory.getLogger(RabbitConsumer.class);
	private final JobWorker worker;
	private final JobService jobs;
	private final JsonMapper json;
	private final Consumer<Throwable> failure;
	private final Runnable readiness;

	RabbitConsumer(Channel channel, JobWorker worker, JobService jobs, JsonMapper json, Consumer<Throwable> failure, Runnable readiness) {
		super(channel);
		this.worker = worker; this.jobs = jobs; this.json = json; this.failure = failure;
		this.readiness = readiness;
	}

	@Override public void handleDelivery(String tag, com.rabbitmq.client.Envelope delivery, AMQP.BasicProperties properties, byte[] body) {
		Envelope trusted = null;
		try {
			readiness.run();
			final Envelope event;
			try {
				event = decode(properties, body);
			} catch (JacksonException | InvalidMessage invalid) {
				reject(delivery.getDeliveryTag(), "INVALID_MESSAGE");
				return;
			}
			final JobWorker.Receipt receipt;
			try {
				receipt = worker.process(event);
			} catch (AppException invalid) {
				if (!invalid.code().equals("INVALID_JOB_EVENT")) throw invalid;
				reject(delivery.getDeliveryTag(), "INVALID_JOB_EVENT");
				return;
			}
			trusted = event;
			try (var trace = new JobLogContext(event)) {
				var deferred = receipt.claim() == ClaimStatus.NOT_READY ? jobs.deferDelivery(event) : null;
				getChannel().basicAck(delivery.getDeliveryTag(), false);
				log.atInfo().addKeyValue("event", "job_delivery_acknowledged").addKeyValue("claim", receipt.claim())
					.addKeyValue("redelivered", delivery.isRedeliver()).addKeyValue("deferred_state", deferred)
					.log("Delivery acknowledged after the authoritative database decision");
			}
		} catch (IOException | RuntimeException unexpected) {
			// Do not ack or start an AMQP requeue loop after an unknown database/handler/ack outcome.
			if (trusted != null) {
				try (var trace = new JobLogContext(trusted)) {
					log.atWarn().addKeyValue("event", "job_delivery_unsettled")
						.addKeyValue("error_type", unexpected.getClass().getSimpleName())
						.log("Delivery acknowledgement is uncertain; a duplicate may arrive after recovery");
				}
			}
			failure.accept(unexpected);
		}
	}

	@Override public void handleCancel(String tag) {
		failure.accept(new IllegalStateException("Broker cancelled the job consumer"));
	}

	private Envelope decode(AMQP.BasicProperties properties, byte[] body) {
		if (body.length > 4096 || !"application/json".equals(properties.getContentType())
				|| !"utf-8".equals(properties.getContentEncoding()) || !RabbitPublisher.MESSAGE_TYPE.equals(properties.getType())) {
			throw new InvalidMessage();
		}
		var event = json.readValue(body, Envelope.class);
		if (event == null || event.eventId() == null || event.requestId() == null
				|| !event.eventId().toString().equals(properties.getMessageId())
				|| !event.requestId().toString().equals(properties.getCorrelationId())) throw new InvalidMessage();
		return event;
	}

	private void reject(long tag, String reason) throws IOException {
		getChannel().basicReject(tag, false);
		log.atWarn().addKeyValue("event", "job_delivery_rejected").addKeyValue("reason", reason)
			.log("Invalid delivery rejected to the diagnostic dead-letter queue; no automatic retry");
	}

	private static final class InvalidMessage extends RuntimeException {
		private static final long serialVersionUID = 1L;
	}
}
