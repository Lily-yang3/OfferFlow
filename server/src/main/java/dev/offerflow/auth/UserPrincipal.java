package dev.offerflow.auth;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import dev.offerflow.common.AppException;

public final class UserPrincipal extends User {
	private static final long serialVersionUID = 1L;
	private final UUID id;
	private final String displayName;
	private final String timeZone;

	public record UserView(UUID id, String username, String displayName, String timeZone) {}

	public UserPrincipal(UserMapper.UserRow user) {
		super(user.username(), user.passwordHash(), List.of(new SimpleGrantedAuthority("ROLE_USER")));
		this.id = user.id();
		this.displayName = user.displayName();
		this.timeZone = user.timeZone();
	}

	public UUID id() { return id; }
	public UserView view() { return new UserView(id, getUsername(), displayName, timeZone); }

	public static UserPrincipal require(Authentication authentication) {
		if (authentication != null && authentication.isAuthenticated() && authentication.getPrincipal() instanceof UserPrincipal user) {
			return user;
		}
		throw new AppException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "请先登录。");
	}
}
