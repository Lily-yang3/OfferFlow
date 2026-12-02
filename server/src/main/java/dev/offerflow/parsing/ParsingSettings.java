package dev.offerflow.parsing;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("offerflow.parsing")
public record ParsingSettings(boolean demoEnabled) {}
