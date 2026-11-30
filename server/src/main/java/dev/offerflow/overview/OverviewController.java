package dev.offerflow.overview;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import dev.offerflow.auth.UserPrincipal;
import dev.offerflow.overview.OverviewService.Overview;

@RestController
public class OverviewController {
	private final OverviewService overview;
	public OverviewController(OverviewService overview) { this.overview = overview; }

	@GetMapping("/api/overview")
	Overview overview(Authentication authentication) {
		return overview.overview(UserPrincipal.require(authentication).id());
	}
}
