package dev.offerflow.evidence;

import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.evidence.EvidenceModels.*;

@RestController
@Validated
@RequestMapping("/api")
public class EvidenceController {
	private final EvidenceService evidence;
	public EvidenceController(EvidenceService evidence) { this.evidence = evidence; }

	@GetMapping("/assets/{asset}/evidence")
	State current(Authentication authentication, @PathVariable UUID asset) {
		return evidence.get(UserPrincipal.require(authentication).id(), asset);
	}

	@PostMapping("/assets/{asset}/evidence")
	@ResponseStatus(org.springframework.http.HttpStatus.CREATED)
	Document importParse(Authentication authentication, @PathVariable UUID asset,
			@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Import input) {
		return evidence.importParse(UserPrincipal.require(authentication).id(), asset, key, input);
	}

	@GetMapping("/assets/{asset}/evidence/revisions")
	Page<Revision> history(Authentication authentication, @PathVariable UUID asset,
			@RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "10") @Min(1) @Max(50) int limit) {
		return evidence.history(UserPrincipal.require(authentication).id(), asset, cursor, limit);
	}

	@GetMapping("/assets/{asset}/evidence/revisions/{revision}")
	Document revision(Authentication authentication, @PathVariable UUID asset, @PathVariable UUID revision) {
		return evidence.revision(UserPrincipal.require(authentication).id(), asset, revision);
	}

	@GetMapping("/evidence/{id}")
	Reference detail(Authentication authentication, @PathVariable UUID id, @RequestParam UUID revision) {
		return evidence.reference(UserPrincipal.require(authentication).id(), id, revision);
	}

	@PostMapping("/evidence/{id}/revisions")
	@ResponseStatus(org.springframework.http.HttpStatus.CREATED)
	Document edit(Authentication authentication, @PathVariable UUID id,
			@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Edit input) {
		return evidence.edit(UserPrincipal.require(authentication).id(), id, key, input);
	}

	@GetMapping("/applications/{application}/interviews/{interview}/evidence")
	Page<Reference> search(Authentication authentication, @PathVariable UUID application, @PathVariable UUID interview,
			@RequestParam(required = false) @Size(max = 200) String q,
			@RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
		return evidence.search(UserPrincipal.require(authentication).id(), application, interview, q, cursor, limit);
	}
}
