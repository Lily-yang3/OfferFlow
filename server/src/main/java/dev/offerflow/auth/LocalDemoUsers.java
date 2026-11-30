package dev.offerflow.auth;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("local")
public class LocalDemoUsers implements ApplicationRunner {
	private final UserMapper users;
	private final PasswordEncoder passwords;
	private final Clock clock;
	private final String demoPassword;

	public LocalDemoUsers(UserMapper users, PasswordEncoder passwords, Clock clock,
			@Value("${OFFERFLOW_DEMO_PASSWORD}") String demoPassword) {
		this.users = users;
		this.passwords = passwords;
		this.clock = clock;
		this.demoPassword = demoPassword;
	}

	@Override
	@Transactional
	public void run(ApplicationArguments arguments) {
		if (demoPassword.length() < 16 || demoPassword.getBytes(StandardCharsets.UTF_8).length > 72) {
			throw new IllegalStateException("Local demo password must contain at least 16 characters and at most 72 UTF-8 bytes.");
		}
		for (var username : new String[] { "demo-a", "demo-b" }) {
			var existing = users.findByUsername(username);
			if (existing == null) {
				users.insert(new UserMapper.UserRow(UUID.randomUUID(), username, passwords.encode(demoPassword),
					username.equals("demo-a") ? "演示账号 A" : "演示账号 B", "UTC", clock.instant()));
			} else if (!passwords.matches(demoPassword, existing.passwordHash())) {
				throw new IllegalStateException("Existing demo credentials differ from .env.app. No existing account was changed.");
			}
		}
	}
}
