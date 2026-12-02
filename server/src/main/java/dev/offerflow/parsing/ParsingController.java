package dev.offerflow.parsing;

import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.jobs.JobModels;
import dev.offerflow.parsing.ParsingModels.*;

@RestController
@Validated
@RequestMapping("/api")
public class ParsingController {
	private final ParsingService parses;
	public ParsingController(ParsingService parses) { this.parses = parses; }

	@GetMapping("/parsing/capabilities")
	Capabilities capabilities() { return parses.capabilities(); }

	@GetMapping("/assets/{asset}/parses")
	Page<View> list(Authentication authentication, @PathVariable UUID asset,
			@RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "5") @Min(1) @Max(50) int limit) {
		return parses.list(UserPrincipal.require(authentication).id(), asset, cursor, limit);
	}

	@PostMapping("/assets/{asset}/parses")
	@ResponseStatus(org.springframework.http.HttpStatus.CREATED)
	View create(Authentication authentication, @PathVariable UUID asset,
			@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Create input) {
		return parses.create(UserPrincipal.require(authentication).id(), asset, key, input);
	}

	@GetMapping("/parses/{id}")
	View detail(Authentication authentication, @PathVariable UUID id) {
		return parses.get(UserPrincipal.require(authentication).id(), id);
	}

	@PostMapping("/parses/{id}/retry")
	View retry(Authentication authentication, @PathVariable UUID id,
			@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody JobModels.VersionInput input) {
		return parses.retry(UserPrincipal.require(authentication).id(), id, key, input);
	}
}
