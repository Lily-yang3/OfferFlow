package dev.offerflow.auth;

import java.time.Instant;
import java.util.UUID;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import dev.offerflow.common.ApiErrors;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SecurityConfigurationTest {
	private final ApplicationContextRunner rateLimitContext = new ApplicationContextRunner()
		.withUserConfiguration(RateLimitConfiguration.class).withPropertyValues(
			"offerflow.auth.login-rate-limit.max-attempts=3", "offerflow.auth.login-rate-limit.window=1m",
			"offerflow.auth.login-rate-limit.max-sources=2", "server.forward-headers-strategy=none");

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties({LoginRateLimitSettings.class, ServerProperties.class, TomcatServerProperties.class})
	static class RateLimitConfiguration {
		@Bean
		LoginRateLimiter limiter(LoginRateLimitSettings settings, ServerProperties server, TomcatServerProperties tomcat) {
			return new SecurityConfiguration().loginRateLimiter(settings, server, tomcat);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"max-attempts=0", "max-attempts=-1", "max-attempts=1001", "max-attempts=not-a-number",
		"max-sources=0", "max-sources=-1", "max-sources=65537", "max-sources=not-a-number",
		"window=0s", "window=-1s", "window=999ms", "window=3600001ms", "window=not-a-duration",
		"window=999999999d"
	})
	void invalidAdmissionConfigurationFailsStartup(String setting) {
		rateLimitContext.withPropertyValues("offerflow.auth.login-rate-limit." + setting).run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).hasStackTraceContaining("offerflow.auth.login-rate-limit");
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"native", "framework", "", "unsupported"})
	void forwardingRewriteCannotSilentlyChangeTheAdmissionIdentity(String strategy) {
		rateLimitContext.withPropertyValues("server.forward-headers-strategy=" + strategy).run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).hasStackTraceContaining("server.forward-headers-strategy");
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"remote-ip-header=X-Forwarded-For", "protocol-header=X-Forwarded-Proto",
		"remoteIpHeader=X-Custom-Client", "protocolHeader=X-Custom-Proto"
	})
	void tomcatHeaderOverridesCannotEnableAddressRewriting(String setting) {
		rateLimitContext.withPropertyValues("server.tomcat.remoteip." + setting).run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
				.hasStackTraceContaining("server.tomcat.remoteip");
		});
	}

	@Test
	void supportedAdmissionConfigurationStartsWithARealLimiter() {
		rateLimitContext.run(context -> {
			assertThat(context).hasNotFailed();
			var limiter = context.getBean(LoginRateLimiter.class);
			var request = new MockHttpServletRequest();
			for (var i = 0; i < 3; i++) limiter.acquire(request);
			assertThatThrownBy(() -> limiter.acquire(request)).isInstanceOf(LoginRateLimiter.Rejected.class);
		});
	}

	@Test
	void canonicalizesLoginNamesBeforeTheBoundLookup() {
		var users = mock(UserMapper.class);
		var row = new UserMapper.UserRow(UUID.randomUUID(), "demo-a", "synthetic-hash", "Synthetic account", "UTC", Instant.EPOCH);
		when(users.findByUsername("demo-a")).thenReturn(row);
		new SecurityConfiguration().userDetailsService(users).loadUserByUsername("  DEMO-A  ");
		verify(users).findByUsername("demo-a");
		verifyNoMoreInteractions(users);
	}

	@Test
	void rejectsMalformedLoginNamesWithoutQueryingTheDatabase() {
		var users = mock(UserMapper.class);
		var service = new SecurityConfiguration().userDetailsService(users);
		for (var value : new String[] {"", "x".repeat(49), "' OR 1=1 --", "a@b"}) {
			assertThatThrownBy(() -> service.loadUserByUsername(value)).isInstanceOf(UsernameNotFoundException.class);
		}
		verifyNoInteractions(users);
	}

	@Test
	void anExpiredSessionWithAnExpectedUserIsNotAnAccountSwitch() throws Exception {
		var errors = mock(ApiErrors.Writer.class);
		var chain = mock(FilterChain.class);
		var request = new MockHttpServletRequest();
		var response = new MockHttpServletResponse();
		request.addHeader("X-Expected-User", UUID.randomUUID().toString());
		SecurityContextHolder.clearContext();
		try {
			new ExpectedUserFilter(errors).doFilter(request, response, chain);
			verify(errors).error(request, response, 401, "UNAUTHENTICATED", "登录已失效，请重新登录。");
			verifyNoMoreInteractions(errors);
			verifyNoInteractions(chain);
		} finally {
			SecurityContextHolder.clearContext();
		}
	}
}
