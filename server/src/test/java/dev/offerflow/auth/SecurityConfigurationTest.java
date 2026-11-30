package dev.offerflow.auth;

import java.time.Instant;
import java.util.UUID;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import dev.offerflow.common.ApiErrors;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SecurityConfigurationTest {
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
