package dev.offerflow.plans;

import java.net.URI;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.plans.PlanModels.*;

@RestController
@Validated
@RequestMapping("/api")
public class PlanController {
	private final PlanService plans;
	private final PlanSubmissionService submissions;
	private final PlanCleanup cleanup;
	public PlanController(PlanService plans, PlanSubmissionService submissions, PlanCleanup cleanup) {
		this.plans = plans; this.submissions = submissions; this.cleanup = cleanup;
	}

	@PostMapping("/plans")
	ResponseEntity<View> create(Authentication auth, @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Create request) {
		var result = plans.create(UserPrincipal.require(auth).id(), key, request);
		return ResponseEntity.created(URI.create("/api/plans/" + result.id())).body(result);
	}
	@GetMapping("/plans/{id}")
	View get(Authentication auth, @PathVariable UUID id) { return plans.get(UserPrincipal.require(auth).id(), id); }
	@GetMapping("/analyses/{id}/plans")
	Page<View> list(Authentication auth, @PathVariable UUID id, @RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "10") @Min(1) @Max(20) int limit) {
		return plans.list(UserPrincipal.require(auth).id(), id, cursor, limit);
	}
	@PutMapping("/plans/{id}")
	View edit(Authentication auth, @PathVariable UUID id, @Valid @RequestBody Edit request) {
		return plans.edit(UserPrincipal.require(auth).id(), id, request);
	}
	@PostMapping("/plans/{id}/reject")
	View reject(Authentication auth, @PathVariable UUID id, @Valid @RequestBody Revision request) {
		return plans.reject(UserPrincipal.require(auth).id(), id, request);
	}
	@PostMapping("/plans/{id}/confirmations")
	ResponseEntity<ConfirmationView> confirm(Authentication auth, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody Confirm request) {
		var result = plans.confirm(UserPrincipal.require(auth).id(), id, key, request);
		return ResponseEntity.created(URI.create("/api/plans/" + id + "/confirmations/" + result.id())).body(result);
	}
	@GetMapping("/plans/{plan}/confirmations/{id}")
	ConfirmationView confirmation(Authentication auth, @PathVariable UUID plan, @PathVariable UUID id) {
		return plans.confirmation(UserPrincipal.require(auth).id(), plan, id);
	}
	@PostMapping("/plans/{id}/submissions")
	ResponseEntity<SubmissionView> submit(Authentication auth, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody Submit request) {
		var result = submissions.submit(UserPrincipal.require(auth).id(), id, key, request);
		return ResponseEntity.status(result.state() == SubmissionState.PROCESSING ? 202 : 200)
			.location(URI.create(result.resultUrl())).body(result);
	}
	@GetMapping("/plan-submissions/{id}")
	SubmissionView submission(Authentication auth, @PathVariable UUID id) { return submissions.get(UserPrincipal.require(auth).id(), id); }
	@GetMapping("/assets/{id}/plan-impact")
	DeletionImpact impact(Authentication auth, @PathVariable UUID id) { return cleanup.impact(UserPrincipal.require(auth).id(), id); }
}
