package dev.offerflow.agents;

import java.io.IOException;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.AppException;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/analyses/{id}/events")
public class AnalysisEventController {
	private final AnalysisEvents events;
	private final AnalysisEventStreams streams;
	public AnalysisEventController(AnalysisEvents events, AnalysisEventStreams streams) { this.events = events; this.streams = streams; }

	@GetMapping
	AnalysisEvents.Batch history(Authentication authentication, @PathVariable UUID id,
			@RequestHeader("X-Expected-User") UUID expected, @RequestParam String after) {
		return events.read(owner(authentication, expected), id, after);
	}

	@GetMapping(value = "/stream", produces = "text/event-stream")
	void stream(Authentication authentication, @PathVariable UUID id, @RequestHeader("X-Expected-User") UUID expected,
			@RequestParam String after, HttpServletRequest request, HttpServletResponse response) throws IOException {
		var owner = owner(authentication, expected);
		events.read(owner, id, after);
		streams.open(owner, id, after, request, response);
	}

	private static UUID owner(Authentication authentication, UUID expected) {
		var owner = UserPrincipal.require(authentication).id();
		if (!owner.equals(expected)) throw new AppException(HttpStatus.UNAUTHORIZED, "SESSION_CHANGED", "当前账号已变化，请重新确认登录状态。");
		return owner;
	}
}
