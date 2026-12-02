package dev.offerflow.reminders;

import java.util.UUID;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.reminders.ReminderModels.*;

@RestController
@RequestMapping("/api")
public class ReminderController {
	private final ReminderService reminders;
	public ReminderController(ReminderService reminders) { this.reminders = reminders; }

	@GetMapping("/applications/{application}/interviews/{interview}/reminders")
	SettingsView settings(Authentication authentication, @PathVariable UUID application, @PathVariable UUID interview) {
		return reminders.settings(UserPrincipal.require(authentication).id(), application, interview);
	}

	@PutMapping("/applications/{application}/interviews/{interview}/reminders")
	SettingsView save(Authentication authentication, @PathVariable UUID application, @PathVariable UUID interview,
			@Valid @RequestBody SettingsInput input) {
		return reminders.save(UserPrincipal.require(authentication).id(), application, interview, input);
	}

	@PostMapping("/reminders/{id}/retry")
	View retry(Authentication authentication, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody VersionInput input) {
		return reminders.retry(UserPrincipal.require(authentication).id(), id, key, input);
	}
}
