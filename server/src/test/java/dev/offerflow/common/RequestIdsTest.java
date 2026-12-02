package dev.offerflow.common;

import java.io.IOException;
import java.util.UUID;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.assertj.core.api.Assertions.*;

class RequestIdsTest {
	@Test
	void requestIdJoinsTheResponseAndLogWithoutRetainingSensitiveInputOrLeakingMdc() throws Exception {
		var logger = (Logger) LoggerFactory.getLogger(RequestIds.class);
		var captured = new ListAppender<ILoggingEvent>() {
			@Override
			protected void append(ILoggingEvent event) {
				event.prepareForDeferredProcessing();
				super.append(event);
			}
		};
		captured.start();
		logger.addAppender(captured);
		var metrics = new SimpleMeterRegistry();
		try {
			var request = new MockHttpServletRequest("POST", "/api/learning/questions/private-name");
			request.setQueryString("answer=secret-body");
			request.addHeader("X-Request-Id", "forged-id");
			request.addHeader("Cookie", "private-cookie");
			request.addParameter("password", "private-password");
			var response = new MockHttpServletResponse();
			new RequestIds(metrics).doFilter(request, response, (req, res) -> {
				assertThat(MDC.get("request_id")).isEqualTo(RequestIds.get(request));
				response.setStatus(409);
			});
			var id = response.getHeader("X-Request-Id");
			assertThat(UUID.fromString(id).toString()).isEqualTo(id);
			assertThat(MDC.get("request_id")).isNull();
			assertThat(captured.list).hasSize(1);
			var event = captured.list.getFirst();
			assertThat(event.getMDCPropertyMap()).containsEntry("request_id", id);
			assertThat(event.getFormattedMessage() + event.getKeyValuePairs()).doesNotContain("secret-body", "private-name", "private-password", "private-cookie", "forged-id");
			assertThat(metrics.get("offerflow.http.requests").tags("area", "learning", "method", "POST", "outcome", "4xx").timer().count()).isEqualTo(1);
		} finally {
			metrics.close();
			logger.detachAppender(captured);
			captured.stop();
			MDC.remove("request_id");
		}
	}

	@Test
	void notificationAndReminderResourceIdsRemainBoundedMetricLabels() throws Exception {
		var metrics = new SimpleMeterRegistry();
		try {
			for (var area : java.util.List.of("notifications", "reminders")) {
				for (int n = 0; n < 2; n++) {
					new RequestIds(metrics).doFilter(new MockHttpServletRequest("POST", "/api/" + area + "/" + UUID.randomUUID() + "/read"),
						new MockHttpServletResponse(), (request, response) -> {});
				}
				assertThat(metrics.get("offerflow.http.requests").tags("area", area, "method", "POST", "outcome", "2xx").timer().count()).isEqualTo(2);
			}
			assertThat(metrics.getMeters()).hasSize(2);
		} finally { metrics.close(); }
	}

	@Test
	void failuresAreMeasuredAndRethrownAndNestedMdcIsRestored() {
		var metrics = new SimpleMeterRegistry();
		try {
			MDC.put("request_id", "outer-context");
			var error = new IOException("synthetic failure");
			assertThatThrownBy(() -> new RequestIds(metrics).doFilter(new MockHttpServletRequest("UNKNOWN-" + UUID.randomUUID(), "/unbounded/" + UUID.randomUUID()),
				new MockHttpServletResponse(), (req, res) -> { throw error; })).isSameAs(error);
			assertThat(MDC.get("request_id")).isEqualTo("outer-context");
			assertThat(metrics.get("offerflow.http.requests").tags("area", "other", "method", "OTHER", "outcome", "5xx").timer().count()).isEqualTo(1);
		} finally { metrics.close(); MDC.remove("request_id"); }
	}
}
