package dev.offerflow.auth;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("offerflow.auth.login-rate-limit")
public record LoginRateLimitSettings(int maxAttempts, Duration window, int maxSources) {
	public LoginRateLimitSettings {
		if (maxAttempts < 1 || maxAttempts > 1000) {
			throw new IllegalArgumentException("offerflow.auth.login-rate-limit.max-attempts must be between 1 and 1000.");
		}
		if (window == null || window.compareTo(Duration.ofSeconds(1)) < 0 || window.compareTo(Duration.ofHours(1)) > 0) {
			throw new IllegalArgumentException("offerflow.auth.login-rate-limit.window must be between 1s and 1h.");
		}
		if (maxSources < 1 || maxSources > 65536) {
			throw new IllegalArgumentException("offerflow.auth.login-rate-limit.max-sources must be between 1 and 65536.");
		}
	}
}
