package dev.offerflow.auth;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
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
}
