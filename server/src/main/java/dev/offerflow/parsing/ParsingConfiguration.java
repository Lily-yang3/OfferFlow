package dev.offerflow.parsing;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobWorker;
import dev.offerflow.providers.OpenAiFileProvider;
import dev.offerflow.providers.DmxApiAudioProvider;
import dev.offerflow.providers.LocalAsrProvider;
import dev.offerflow.providers.LocalAsrSettings;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ParsingSettings.class, LocalAsrSettings.class})
public class ParsingConfiguration {
	@Bean
	ProviderAdapter demoParsingProvider(OpenAiFileProvider real, DmxApiAudioProvider dmx, LocalAsrProvider local) {
		return new ParsingProviders(new DemoProvider(), real, dmx, local);
	}

	@Bean(ParsingService.STEP)
	JobWorker.Handler parseMaterial(ParsingService parses, UsageBudgetService usage, ProviderAdapter provider, JsonMapper json) {
		return new ParsingHandler(parses, usage, provider, json);
	}
}
