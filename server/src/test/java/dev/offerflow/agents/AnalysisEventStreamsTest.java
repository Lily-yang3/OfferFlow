package dev.offerflow.agents;

import java.time.*;
import java.util.*;
import jakarta.servlet.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.auth.*;
import dev.offerflow.common.AppException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnalysisEventStreamsTest {
	static MockHttpSession session(UUID owner) {
		var session = new MockHttpSession();
		var user = new UserPrincipal(new UserMapper.UserRow(owner, "synthetic", "unused", "Synthetic", "UTC", Instant.now()));
		session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
			new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities())));
		return session;
	}
	@Test void liveSessionIsRecheckedForExpiryReplacementAndInvalidation() {
		var owner = UUID.randomUUID();
		var session = session(owner);
		session.setMaxInactiveInterval(1);
		var gate = new AnalysisSession(session, session.getId(), owner);
		assertThat(gate.rejection(session.getLastAccessedTime())).isNull();
		assertThat(gate.rejection(session.getLastAccessedTime() + 1000)).isEqualTo("UNAUTHENTICATED");
		session.changeSessionId();
		assertThat(gate.rejection(session.getLastAccessedTime())).isEqualTo("SESSION_CHANGED");
		session.invalidate();
		assertThat(gate.rejection(System.currentTimeMillis())).isEqualTo("UNAUTHENTICATED");
	}
	@Test void stalledNonblockingOutputsAndAdmissionsStayBoundedWithoutBorrowingDatabaseConnections() throws Exception {
		var events = mock(AnalysisEvents.class);
		var metrics = new SimpleMeterRegistry();
		var clock = mock(Clock.class);
		var now = System.currentTimeMillis();
		when(clock.millis()).thenReturn(now);
		var streams = new AnalysisEventStreams(events, JsonMapper.builder().build(), metrics, clock);
		var output = mock(ServletOutputStream.class);
		when(output.isReady()).thenReturn(false);
		var owner = UUID.randomUUID();
		try {
			for (var index = 0; index < 4; index++) open(streams, output, owner);
			assertThatExceptionOfType(AppException.class).isThrownBy(() -> open(streams, output, owner))
				.satisfies(error -> assertThat(error.code()).isEqualTo("ANALYSIS_STREAM_LIMIT"));
			for (var index = 4; index < 24; index++) open(streams, output, UUID.randomUUID());
			assertThatExceptionOfType(AppException.class).isThrownBy(() -> open(streams, output, UUID.randomUUID()));
			verify(output, timeout(2000).atLeast(24)).isReady();
			when(clock.millis()).thenReturn(now + 6000);
			var deadline = System.nanoTime() + 3_000_000_000L;
			while (metrics.get("offerflow.analysis.stream.active").gauge().value() != 0 && System.nanoTime() < deadline) Thread.sleep(10);
			assertThat(metrics.get("offerflow.analysis.stream.active").gauge().value()).isZero();
			assertThat(metrics.get("offerflow.analysis.stream.closed").tag("reason", "slow_client").counter().count()).isEqualTo(24);
			verifyNoInteractions(events);
			verify(output, never()).write(any(byte[].class));
		} finally { streams.shutdown(); metrics.close(); }
	}
	private static void open(AnalysisEventStreams streams, ServletOutputStream output, UUID owner) throws Exception {
		var request = new MockHttpServletRequest();
		request.setAsyncSupported(true); request.setSession(session(owner));
		var response = new MockHttpServletResponse() {
			@Override public ServletOutputStream getOutputStream() { return output; }
		};
		streams.open(owner, UUID.randomUUID(), "0", request, response);
	}
}
