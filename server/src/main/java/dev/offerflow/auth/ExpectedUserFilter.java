package dev.offerflow.auth;

import java.io.IOException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import dev.offerflow.common.ApiErrors;

final class ExpectedUserFilter extends OncePerRequestFilter {
	private final ApiErrors.Writer errors;

	ExpectedUserFilter(ApiErrors.Writer errors) { this.errors = errors; }

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		var expected = request.getHeader("X-Expected-User");
		if (expected != null) {
			var authentication = SecurityContextHolder.getContext().getAuthentication();
			// This is only a stale-tab precondition; resource ownership always comes from the session.
			if (authentication == null || !authentication.isAuthenticated()
					|| !(authentication.getPrincipal() instanceof UserPrincipal user)) {
				errors.error(request, response, 401, "UNAUTHENTICATED", "登录已失效，请重新登录。");
				return;
			}
			if (!user.id().toString().equalsIgnoreCase(expected)) {
				errors.error(request, response, 401, "SESSION_CHANGED", "当前账号已变化，请重新确认登录状态。");
				return;
			}
		}
		chain.doFilter(request, response);
	}
}
