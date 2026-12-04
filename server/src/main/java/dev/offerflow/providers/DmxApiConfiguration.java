package dev.offerflow.providers;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DmxApiSettings.class)
public class DmxApiConfiguration {
	@Bean(destroyMethod = "close")
	DmxApiClient dmxApiClient(DmxApiSettings settings, JsonMapper json, Environment environment) {
		return new DmxApiClient(settings, json, new DmxApiCredentials(settings, KeychainCredential.system(),
			() -> environment.getProperty("OFFERFLOW_DMXAPI_API_KEY")));
	}
}
