package dev.offerflow.reminders;

import java.util.UUID;
import jakarta.validation.constraints.*;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.reminders.ReminderModels.*;

@RestController
@Validated
@RequestMapping("/api/notifications")
public class NotificationController {
	private final NotificationService notifications;
	public NotificationController(NotificationService notifications) { this.notifications = notifications; }

	@GetMapping
	Page<Notice> list(Authentication authentication, @RequestParam(defaultValue = "false") boolean unread,
			@RequestParam(required = false) @Size(max = 200) String cursor,
			@RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
		return notifications.list(UserPrincipal.require(authentication).id(), unread, cursor, limit);
	}

	@GetMapping("/unread-count")
	Unread unread(Authentication authentication) { return notifications.unread(UserPrincipal.require(authentication).id()); }

	@PostMapping("/{id}/read")
	Notice read(Authentication authentication, @PathVariable UUID id) {
		return notifications.read(UserPrincipal.require(authentication).id(), id);
	}
}
