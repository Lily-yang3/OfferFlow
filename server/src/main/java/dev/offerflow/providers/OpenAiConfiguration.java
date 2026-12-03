package dev.offerflow.providers;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OpenAiSettings.class)
public class OpenAiConfiguration {
	@Bean(destroyMethod = "close")
	OpenAiClient openAiClient(OpenAiSettings settings, JsonMapper json) { return new OpenAiClient(settings, json); }
}
