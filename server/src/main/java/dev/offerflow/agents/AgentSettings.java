package dev.offerflow.agents;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("offerflow.agents")
public record AgentSettings(boolean demoEnabled) {}
