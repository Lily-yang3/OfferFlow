package dev.offerflow.common;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CoreConfiguration {
	@Bean
	Clock clock() { return Clock.systemUTC(); }
}
