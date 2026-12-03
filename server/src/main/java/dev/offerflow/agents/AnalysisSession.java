package dev.offerflow.agents;

import java.util.UUID;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import dev.offerflow.auth.UserPrincipal;

record AnalysisSession(HttpSession session, String sessionId, UUID owner) {
	String rejection(long now) {
		if (session == null) return "UNAUTHENTICATED";
		try {
			var timeout = session.getMaxInactiveInterval();
			if (timeout > 0 && now - session.getLastAccessedTime() >= timeout * 1000L) return "UNAUTHENTICATED";
			var stored = session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
			if (!(stored instanceof SecurityContext context) || context.getAuthentication() == null
					|| !context.getAuthentication().isAuthenticated()
					|| !(context.getAuthentication().getPrincipal() instanceof UserPrincipal user)) return "UNAUTHENTICATED";
			if (!owner.equals(user.id()) || !sessionId.equals(session.getId())) return "SESSION_CHANGED";
			return null;
		} catch (IllegalStateException invalidated) {
			return "UNAUTHENTICATED";
		}
	}
}
