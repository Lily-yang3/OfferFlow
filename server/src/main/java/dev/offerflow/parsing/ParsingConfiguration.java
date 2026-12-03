package dev.offerflow.parsing;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobWorker;
import dev.offerflow.providers.OpenAiFileProvider;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ParsingSettings.class)
public class ParsingConfiguration {
	@Bean
	ProviderAdapter demoParsingProvider(OpenAiFileProvider real) { return new ParsingProviders(new DemoProvider(), real); }

	@Bean(ParsingService.STEP)
	JobWorker.Handler parseMaterial(ParsingService parses, UsageBudgetService usage, ProviderAdapter provider, JsonMapper json) {
		return new ParsingHandler(parses, usage, provider, json);
	}
}
