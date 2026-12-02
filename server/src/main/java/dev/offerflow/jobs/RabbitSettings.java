package dev.offerflow.jobs;

import com.rabbitmq.client.ConnectionFactory;
import jakarta.validation.constraints.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("offerflow.rabbit")
public record RabbitSettings(
	@NotBlank String host,
	@DefaultValue("5672") @Min(1) @Max(65535) int port,
	@NotBlank String username,
	@NotBlank String password,
	@DefaultValue("/") @NotBlank String virtualHost,
	@DefaultValue("offerflow.jobs") @Pattern(regexp = "[a-zA-Z0-9._-]{1,120}") String exchange,
	@DefaultValue("offerflow.jobs") @Pattern(regexp = "[a-zA-Z0-9._-]{1,120}") String queue,
	@DefaultValue("jobs") @Pattern(regexp = "[a-zA-Z0-9._-]{1,120}") String routingKey
) {
	static final int CONFIRM_TIMEOUT_MILLIS = 5000;

	ConnectionFactory connectionFactory() {
		var factory = new ConnectionFactory();
		factory.setHost(host);
		factory.setPort(port);
		factory.setUsername(username);
		factory.setPassword(password);
		factory.setVirtualHost(virtualHost);
		factory.setConnectionTimeout(3000);
		factory.setHandshakeTimeout(3000);
		factory.setChannelRpcTimeout(3000);
		factory.setShutdownTimeout(1000);
		factory.setRequestedHeartbeat(10);
		factory.setAutomaticRecoveryEnabled(false);
		factory.setTopologyRecoveryEnabled(false);
		return factory;
	}

	String rejectedExchange() { return exchange + ".rejected"; }
	String rejectedQueue() { return queue + ".rejected"; }

	@Override public String toString() { return "RabbitSettings[connection details redacted]"; }
}
