package dev.offerflow.applications;

import java.net.URI;
import java.time.LocalDate;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.applications.ApplicationModels.*;

@RestController
@Validated
@RequestMapping("/api/applications")
public class ApplicationController {
	private final ApplicationService applications;
	public ApplicationController(ApplicationService applications) { this.applications = applications; }

	@GetMapping
	Page<ApplicationView> list(Authentication authentication, @RequestParam(required = false) Stage stage,
			@RequestParam(required = false) @Size(max = 100) String q,
			@RequestParam(name = "follow_up_by", required = false) LocalDate followUpBy,
			@RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
		return applications.list(UserPrincipal.require(authentication).id(), stage, q, followUpBy, cursor, limit);
	}

	@PostMapping
	ResponseEntity<Created> create(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody CreateApplication input) {
		var result = applications.create(UserPrincipal.require(authentication).id(), key, input);
		return ResponseEntity.created(URI.create("/api/applications/" + result.id())).body(result);
	}

	@GetMapping("/{id}")
	ApplicationView detail(Authentication authentication, @PathVariable UUID id) {
		return applications.detail(UserPrincipal.require(authentication).id(), id);
	}

	@PatchMapping("/{id}")
	ApplicationView stage(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody ChangeStage input) {
		return applications.changeStage(UserPrincipal.require(authentication).id(), id, input);
	}

	@PutMapping("/{id}")
	ApplicationView edit(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody EditApplication input) {
		return applications.edit(UserPrincipal.require(authentication).id(), id, input);
	}

	@GetMapping("/{id}/materials")
	MaterialPage materials(Authentication authentication, @PathVariable UUID id,
			@RequestParam(required = false) @Min(1) Integer before,
			@RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
		return applications.materials(UserPrincipal.require(authentication).id(), id, before, limit);
	}

	@GetMapping("/{id}/history")
	HistoryPage history(Authentication authentication, @PathVariable UUID id,
			@RequestParam(required = false) @Min(0) Long before,
			@RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
		return applications.history(UserPrincipal.require(authentication).id(), id, before, limit);
	}

	@PostMapping("/{id}/materials")
	ApplicationView addMaterials(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody AddMaterials input) {
		return applications.addMaterials(UserPrincipal.require(authentication).id(), id, input);
	}

	@GetMapping("/{id}/interviews")
	Page<InterviewView> interviews(Authentication authentication, @PathVariable UUID id,
			@RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
		return applications.interviews(UserPrincipal.require(authentication).id(), id, cursor, limit);
	}

	@PostMapping("/{id}/interviews")
	ResponseEntity<Created> addInterview(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody InterviewInput input) {
		var result = applications.addInterview(UserPrincipal.require(authentication).id(), id, input);
		return ResponseEntity.created(URI.create("/api/applications/" + id + "/interviews/" + result.id())).body(result);
	}

	@PatchMapping("/{id}/interviews/{interview}")
	InterviewView editInterview(Authentication authentication, @PathVariable UUID id, @PathVariable UUID interview,
			@Valid @RequestBody InterviewInput input) {
		return applications.editInterview(UserPrincipal.require(authentication).id(), id, interview, input);
	}

	@GetMapping("/{id}/interviews/{interview}")
	InterviewView interview(Authentication authentication, @PathVariable UUID id, @PathVariable UUID interview) {
		return applications.interview(UserPrincipal.require(authentication).id(), id, interview);
	}
}
