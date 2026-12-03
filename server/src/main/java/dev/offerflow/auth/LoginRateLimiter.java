package dev.offerflow.auth;

import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;

final class LoginRateLimiter {
	private final LoginRateLimitSettings settings;
	private final long windowNanos;
	private final LongSupplier ticker;
	private final LinkedHashMap<String, Window> sources = new LinkedHashMap<>();

	LoginRateLimiter(LoginRateLimitSettings settings) { this(settings, System::nanoTime); }

	LoginRateLimiter(LoginRateLimitSettings settings, LongSupplier ticker) {
		this.settings = settings;
		this.windowNanos = settings.window().toNanos();
		this.ticker = ticker;
	}

	synchronized void acquire(HttpServletRequest request) {
		var source = request.getRemoteAddr();
		if (source == null || source.isBlank()) {
			throw new AuthenticationServiceException("Login transport address is unavailable.");
		}
		var now = ticker.getAsLong();
		// Equal lifetimes and monotonic starts keep insertion order in expiration order.
		while (!sources.isEmpty() && now - sources.firstEntry().getValue().started >= windowNanos) {
			sources.pollFirstEntry();
		}
		var window = sources.get(source);
		if (window == null) {
			if (sources.size() == settings.maxSources()) {
				throw rejected(now, sources.firstEntry().getValue());
			}
			window = new Window(now);
			sources.put(source, window);
		}
		if (window.attempts == settings.maxAttempts()) throw rejected(now, window);
		window.attempts++;
	}

	private Rejected rejected(long now, Window window) {
		var remaining = windowNanos - (now - window.started);
		return new Rejected(TimeUnit.NANOSECONDS.toSeconds(remaining - 1) + 1);
	}

	synchronized int trackedSourceCount() { return sources.size(); }

	private static final class Window {
		final long started;
		int attempts;
		Window(long started) { this.started = started; }
	}

	static final class Rejected extends AuthenticationException {
		private static final long serialVersionUID = 1L;
		private final long retryAfterSeconds;

		Rejected(long retryAfterSeconds) {
			super("Login rate limit exceeded.");
			this.retryAfterSeconds = retryAfterSeconds;
		}

		long retryAfterSeconds() { return retryAfterSeconds; }
	}
}
