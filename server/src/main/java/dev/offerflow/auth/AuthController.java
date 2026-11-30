package dev.offerflow.auth;

import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
	private final UserMapper users;
	public AuthController(UserMapper users) { this.users = users; }
	public record CsrfView(String headerName, String token) {}

	@GetMapping("/csrf")
	CsrfView csrf(CsrfToken token) { return new CsrfView(token.getHeaderName(), token.getToken()); }

	@GetMapping("/me")
	UserPrincipal.UserView me(Authentication authentication) {
		var user = users.view(UserPrincipal.require(authentication).id());
		if (user == null) throw dev.offerflow.common.AppException.notFound();
		return user;
	}
}
