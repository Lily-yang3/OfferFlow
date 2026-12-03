package dev.offerflow.recovery;

import java.io.IOException;
import java.util.List;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.ApiErrors;
import dev.offerflow.common.RequestIds;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecoveryFilterTest {
	private final RecoveryJournal journal = mock(RecoveryJournal.class);
	private final JsonMapper json = JsonMapper.builder().propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
	private final RecoveryFilter filter = new RecoveryFilter(journal, new ApiErrors.Writer(json));
	private final FilterChain business = mock(FilterChain.class);

	@Test
	void aQuarantinedGateClosesHealthAndBusinessBeforeTheInnerChain() throws Exception {
		doThrow(new RecoveryJournal.Blocked()).when(journal).assertReady();
		for (var path : List.of("/api/health", "/api/assets/private-fixture")) {
			var metrics = new SimpleMeterRegistry();
			try {
				var request = new MockHttpServletRequest("GET", path);
				request.addHeader("Cookie", "synthetic-private-cookie");
				var response = new MockHttpServletResponse();
				new RequestIds(metrics).doFilter(request, response, (req, res) -> filter.doFilter(req, res, business));
				var body = json.readTree(response.getContentAsByteArray());
				assertThat(response.getStatus()).isEqualTo(503);
				assertThat(body.get("code").asString()).isEqualTo("RECOVERY_REQUIRED");
				assertThat(body.get("retryable").asBoolean()).isFalse();
				assertThat(body.get("request_id").asString()).isEqualTo(response.getHeader("X-Request-Id"));
				assertThat(response.getContentAsString()).doesNotContain("private-fixture", "synthetic-private-cookie");
			} finally { metrics.close(); }
		}
		verifyNoInteractions(business);
	}

	@Test
	void journalReadFailureIsAnExplicitDependencyFailureNotAReadyFallback() throws Exception {
		doThrow(new DataAccessResourceFailureException("synthetic-private-diagnostic")).when(journal).assertReady();
		var response = new MockHttpServletResponse();
		filter.doFilter(new MockHttpServletRequest("GET", "/api/health"), response, business);
		var body = json.readTree(response.getContentAsByteArray());
		assertThat(response.getStatus()).isEqualTo(503);
		assertThat(body.get("code").asString()).isEqualTo("DEPENDENCY_UNAVAILABLE");
		assertThat(body.get("retryable").asBoolean()).isTrue();
		assertThat(response.getContentAsString()).doesNotContain("synthetic-private-diagnostic");
		verifyNoInteractions(business);
	}

	@Test
	void aReadyGateDelegatesWithoutChangingBusinessFailures() throws Exception {
		var request = new MockHttpServletRequest("GET", "/api/assets");
		var response = new MockHttpServletResponse();
		var failure = new IOException("synthetic downstream failure");
		doThrow(failure).when(business).doFilter(request, response);
		assertThatThrownBy(() -> filter.doFilter(request, response, business)).isSameAs(failure);
		var order = inOrder(journal, business);
		order.verify(journal).assertReady();
		order.verify(business).doFilter(request, response);
		assertThat(response.getStatus()).isEqualTo(200);
	}
}
