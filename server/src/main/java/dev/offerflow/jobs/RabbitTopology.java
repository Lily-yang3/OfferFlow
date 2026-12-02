package dev.offerflow.jobs;

import java.io.IOException;
import java.util.Map;
import com.rabbitmq.client.Channel;

final class RabbitTopology {
	private RabbitTopology() {}

	static void declare(Channel channel, RabbitSettings settings) throws IOException {
		channel.exchangeDeclare(settings.exchange(), "direct", true);
		channel.exchangeDeclare(settings.rejectedExchange(), "direct", true);
		channel.queueDeclare(settings.rejectedQueue(), true, false, false, Map.of("x-queue-type", "classic"));
		channel.queueBind(settings.rejectedQueue(), settings.rejectedExchange(), settings.routingKey());
		channel.queueDeclare(settings.queue(), true, false, false, Map.of(
			"x-queue-type", "classic", "x-dead-letter-exchange", settings.rejectedExchange(),
			"x-dead-letter-routing-key", settings.routingKey()));
		channel.queueBind(settings.queue(), settings.exchange(), settings.routingKey());
	}
}
