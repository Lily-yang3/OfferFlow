package dev.offerflow.parsing;

import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.parsing.UsageModels.*;

@RestController
@Validated
@RequestMapping("/api/usage/slots")
public class UsageController {
	private final UsageRecoveryService recovery;
	public UsageController(UsageRecoveryService recovery) { this.recovery = recovery; }
	@GetMapping
	SlotSummary slots(Authentication authentication) { return recovery.slots(UserPrincipal.require(authentication).id()); }
	@PostMapping("/{step}/{generation}/recover")
	Recovery recover(Authentication authentication, @PathVariable UUID step, @PathVariable @Min(1) long generation,
			@RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody Recover input) {
		return recovery.recover(UserPrincipal.require(authentication).id(), step, generation, key, input);
	}
}
