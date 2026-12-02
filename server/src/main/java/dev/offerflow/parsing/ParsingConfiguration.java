package dev.offerflow.parsing;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobWorker;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ParsingSettings.class)
public class ParsingConfiguration {
	@Bean
	ProviderAdapter demoParsingProvider() { return new DemoProvider(); }

	@Bean(ParsingService.STEP)
	@ConditionalOnProperty(name = "offerflow.parsing.demo-enabled", havingValue = "true")
	JobWorker.Handler parseMaterial(ParsingService parses, UsageBudgetService usage, ProviderAdapter provider, JsonMapper json) {
		return new ParsingHandler(parses, usage, provider, json);
	}
}
