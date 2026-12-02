package dev.offerflow.jobs;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobModels.Envelope;
import dev.offerflow.jobs.OutboxDispatcher.Confirmation;

public final class RabbitPublisher implements OutboxDispatcher.Transport {
	static final String MESSAGE_TYPE = "offerflow.job.v1";
	private static final Logger log = LoggerFactory.getLogger(RabbitPublisher.class);
	private final ConnectionFactory factory;
	private final RabbitSettings settings;
	private final JsonMapper json;

	public RabbitPublisher(RabbitSettings settings, JsonMapper json) {
		this(settings.connectionFactory(), settings, json);
	}

	RabbitPublisher(ConnectionFactory factory, RabbitSettings settings, JsonMapper json) {
		this.factory = factory; this.settings = settings; this.json = json;
	}

	@Override public Confirmation publish(Envelope event) {
		OutboxDispatcher.outsideTransaction();
		var body = json.writeValueAsBytes(event);
		var properties = new AMQP.BasicProperties.Builder().contentType("application/json").contentEncoding("utf-8")
			.deliveryMode(2).type(MESSAGE_TYPE).messageId(event.eventId().toString())
			.correlationId(event.requestId().toString()).build();
		Connection connection = null;
		try {
			connection = factory.newConnection("offerflow-job-publisher");
			var channel = connection.createChannel();
			channel.confirmSelect();
			var returned = new AtomicBoolean();
			channel.addReturnListener(message -> returned.set(true));
			// A fresh channel carries exactly one event. RabbitMQ sends its mandatory return before its confirm.
			channel.basicPublish(settings.exchange(), settings.routingKey(), true, properties, body);
			var confirmed = channel.waitForConfirms(RabbitSettings.CONFIRM_TIMEOUT_MILLIS);
			return returned.get() ? Confirmation.UNROUTABLE : confirmed ? Confirmation.CONFIRMED : Confirmation.NACKED;
		} catch (IOException | TimeoutException | ShutdownSignalException failure) {
			log.atWarn().addKeyValue("event", "job_publish_unknown")
				.addKeyValue("error_type", failure.getClass().getSimpleName()).log("Publication was not confirmed");
			return Confirmation.UNKNOWN;
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			log.atWarn().addKeyValue("event", "job_publish_interrupted").log("Publication confirmation was interrupted");
			return Confirmation.UNKNOWN;
		} finally {
			if (connection != null) connection.abort(1000);
		}
	}
}
