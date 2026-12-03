package dev.offerflow.agents;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.agents.AgentModels.*;

@RestController
@Validated
@RequestMapping("/api")
public class AgentController {
	private final AgentService agents;
	public AgentController(AgentService agents) { this.agents = agents; }
	@GetMapping("/agents/capabilities")
	Capabilities capabilities() { return agents.capabilities(); }

	@PostMapping("/analyses")
	ResponseEntity<View> create(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Create request) {
		return accepted(agents.create(UserPrincipal.require(authentication).id(), key, request));
	}
	@GetMapping("/analyses/{id}")
	View get(Authentication authentication, @PathVariable UUID id) { return agents.get(UserPrincipal.require(authentication).id(), id); }
	@GetMapping("/analyses/{id}/history")
	List<HistoryItem> history(Authentication authentication, @PathVariable UUID id) { return agents.history(UserPrincipal.require(authentication).id(), id); }
	@GetMapping("/analyses/{id}/actions/{action}")
	ActionDetail action(Authentication authentication, @PathVariable UUID id, @PathVariable UUID action) {
		return agents.action(UserPrincipal.require(authentication).id(), id, action);
	}
	@GetMapping("/applications/{application}/interviews/{interview}/analyses")
	Page<View> list(Authentication authentication, @PathVariable UUID application, @PathVariable UUID interview,
			@RequestParam(required = false) @Size(max = 200) String cursor, @RequestParam(defaultValue = "5") @Min(1) @Max(20) int limit) {
		return agents.list(UserPrincipal.require(authentication).id(), application, interview, cursor, limit);
	}
	@PostMapping("/analyses/{id}/resume")
	ResponseEntity<View> resume(Authentication authentication, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody Resume request) { return accepted(agents.resume(UserPrincipal.require(authentication).id(), id, key, request)); }
	@PostMapping("/analyses/{id}/retry")
	ResponseEntity<View> retry(Authentication authentication, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody VersionInput request) { return accepted(agents.retry(UserPrincipal.require(authentication).id(), id, key, request)); }
	@PostMapping("/analyses/{id}/cancel")
	View cancel(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody VersionInput request) {
		return agents.cancel(UserPrincipal.require(authentication).id(), id, request);
	}
	private static ResponseEntity<View> accepted(View view) {
		return ResponseEntity.accepted().location(URI.create("/api/analyses/" + view.id())).body(view);
	}
}
