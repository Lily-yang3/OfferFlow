package dev.offerflow.providers;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DmxApiSettings.class)
public class DmxApiConfiguration {
	@Bean(destroyMethod = "close")
	DmxApiClient dmxApiClient(DmxApiSettings settings, JsonMapper json) {
		return new DmxApiClient(settings, json, new DmxApiCredentials(settings, KeychainCredential.system()));
	}
}
