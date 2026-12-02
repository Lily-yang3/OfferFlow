package dev.offerflow.common;

import java.io.IOException;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIds extends OncePerRequestFilter {
	private static final String ATTRIBUTE = RequestIds.class.getName() + ".id";
	private static final Logger log = LoggerFactory.getLogger(RequestIds.class);
	private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
	private static final Set<String> AREAS = Set.of("auth", "applications", "calendar", "learning", "overview", "jobs", "reminders", "notifications", "health");
	private final MeterRegistry metrics;

	public RequestIds(MeterRegistry metrics) { this.metrics = metrics; }

	public static String get(HttpServletRequest request) {
		if (request.getAttribute(ATTRIBUTE) instanceof String id) {
			return id;
		}
		var id = UUID.randomUUID().toString();
		request.setAttribute(ATTRIBUTE, id);
		return id;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws IOException, ServletException {
		var id = get(request);
		response.setHeader("X-Request-Id", id);
		var previous = MDC.get("request_id");
		MDC.put("request_id", id);
		var started = System.nanoTime();
		var completed = false;
		try {
			chain.doFilter(request, response);
			completed = true;
		} finally {
			try {
				var elapsed = System.nanoTime() - started;
				var method = METHODS.contains(request.getMethod()) ? request.getMethod() : "OTHER";
				var segments = request.getRequestURI().split("/", 4);
				var area = segments.length >= 3 && segments[1].equals("api") && AREAS.contains(segments[2]) ? segments[2] : "other";
				var status = completed ? response.getStatus() : 500;
				var outcome = status >= 100 && status < 600 ? (status / 100) + "xx" : "other";
				metrics.timer("offerflow.http.requests", "area", area, "method", method, "outcome", outcome)
					.record(elapsed, TimeUnit.NANOSECONDS);
				log.atInfo().addKeyValue("event", "http_request").addKeyValue("area", area).addKeyValue("method", method)
					.addKeyValue("status", status).addKeyValue("duration_ms", elapsed / 1_000_000.0).log("Request completed");
			} finally {
				if (previous == null) MDC.remove("request_id"); else MDC.put("request_id", previous);
			}
		}
	}
}
