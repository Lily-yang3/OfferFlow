package dev.offerflow.calendar;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.applications.ApplicationModels.Created;
import dev.offerflow.calendar.CalendarModels.*;

@RestController
@RequestMapping("/api/calendar")
public class CalendarController {
	private final CalendarService calendar;
	public CalendarController(CalendarService calendar) { this.calendar = calendar; }

	@GetMapping
	CalendarView list(Authentication authentication, @RequestParam Instant from, @RequestParam Instant to) {
		return calendar.list(owner(authentication), from, to);
	}

	@GetMapping("/settings")
	Settings settings(Authentication authentication) { return calendar.settings(owner(authentication)); }

	@PutMapping("/settings")
	Settings updateSettings(Authentication authentication, @Valid @RequestBody SettingsInput input) {
		return calendar.updateSettings(owner(authentication), input);
	}

	@GetMapping("/events/{id}")
	Event event(Authentication authentication, @PathVariable UUID id) { return calendar.event(owner(authentication), id); }

	@PostMapping("/events")
	ResponseEntity<Created> createEvent(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody EventInput input) {
		var result = calendar.createEvent(owner(authentication), key, input);
		return ResponseEntity.created(URI.create("/api/calendar/events/" + result.id())).body(result);
	}

	@PutMapping("/events/{id}")
	Event editEvent(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody EditEvent input) {
		return calendar.editEvent(owner(authentication), id, input);
	}

	@PostMapping("/events/{id}/cancel")
	Event cancelEvent(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody VersionInput input) {
		return calendar.cancelEvent(owner(authentication), id, input);
	}

	@GetMapping("/availability/{id}")
	Window window(Authentication authentication, @PathVariable UUID id) { return calendar.window(owner(authentication), id); }

	@PostMapping("/availability")
	ResponseEntity<Created> createWindow(Authentication authentication, @RequestHeader("Idempotency-Key") UUID key,
			@Valid @RequestBody WindowInput input) {
		var result = calendar.createWindow(owner(authentication), key, input);
		return ResponseEntity.created(URI.create("/api/calendar/availability/" + result.id())).body(result);
	}

	@PutMapping("/availability/{id}")
	Window editWindow(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody EditWindow input) {
		return calendar.editWindow(owner(authentication), id, input);
	}

	@PostMapping("/availability/{id}/cancel")
	Window cancelWindow(Authentication authentication, @PathVariable UUID id, @Valid @RequestBody VersionInput input) {
		return calendar.cancelWindow(owner(authentication), id, input);
	}

	private static UUID owner(Authentication authentication) { return UserPrincipal.require(authentication).id(); }
}
