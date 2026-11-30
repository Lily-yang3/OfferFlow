package dev.offerflow.jobs;

import java.util.UUID;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.jobs.JobModels.*;

@RestController
@RequestMapping("/api/jobs")
public class JobController {
	private final JobService jobs;
	public JobController(JobService jobs) { this.jobs = jobs; }

	@GetMapping("/{id}")
	JobView get(Authentication authentication, @PathVariable UUID id) {
		return jobs.get(UserPrincipal.require(authentication).id(), id);
	}

	@PostMapping("/{id}/cancel")
	JobView cancel(Authentication authentication, @PathVariable UUID id, @RequestBody @Valid VersionInput input) {
		return jobs.cancel(UserPrincipal.require(authentication).id(), id, input.version());
	}
}
