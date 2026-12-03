package dev.offerflow.auth;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AuthenticationServiceException;
import static org.assertj.core.api.Assertions.*;

class LoginRateLimiterTest {
	@Test
	void admitsExactlyTheLimitAndRestoresItAtTheOriginalWindowBoundary() {
		var time = new AtomicLong();
		var limiter = limiter(3, Duration.ofMillis(1500), 2, time);
		var source = source("192.0.2.1");
		for (var i = 0; i < 3; i++) limiter.acquire(source);
		assertThat(reject(limiter, source).retryAfterSeconds()).isEqualTo(2);
		time.set(Duration.ofMillis(500).toNanos());
		assertThat(reject(limiter, source).retryAfterSeconds()).isEqualTo(1);
		time.set(Duration.ofMillis(1500).toNanos() - 1);
		assertThat(reject(limiter, source).retryAfterSeconds()).isEqualTo(1);
		time.incrementAndGet();
		for (var i = 0; i < 3; i++) limiter.acquire(source);
		assertThat(reject(limiter, source).retryAfterSeconds()).isEqualTo(2);
		assertThat(limiter.trackedSourceCount()).isEqualTo(1);
	}

	@Test
	void elapsedTimeAlsoWorksAcrossTheMonotonicCounterWraparound() {
		var time = new AtomicLong(Long.MAX_VALUE - 100);
		var limiter = limiter(1, Duration.ofSeconds(1), 1, time);
		var source = source("192.0.2.1");
		limiter.acquire(source);
		time.addAndGet(Duration.ofSeconds(1).toNanos() - 1);
		assertThat(reject(limiter, source).retryAfterSeconds()).isEqualTo(1);
		time.incrementAndGet();
		limiter.acquire(source);
		assertThat(limiter.trackedSourceCount()).isEqualTo(1);
	}

	@Test
	void forwardingHeadersCannotCreateIdentitiesOrSpendAnotherPeersAllowance() {
		var limiter = limiter(2, Duration.ofMinutes(1), 2, new AtomicLong());
		for (var claimed : List.of("192.0.2.1", "203.0.113.8")) {
			var attacker = source("192.0.2.2");
			attacker.addHeader("Forwarded", "for=\"" + claimed + "\";proto=https");
			attacker.addHeader("X-Forwarded-For", claimed + ", 127.0.0.1");
			attacker.addHeader("X-Real-IP", claimed);
			attacker.addHeader("True-Client-IP", claimed);
			attacker.addParameter("username", "different-" + claimed);
			limiter.acquire(attacker);
		}
		var rotating = source("192.0.2.2");
		rotating.addHeader("Forwarded", "for=198.51.100.10");
		rotating.addHeader("X-Forwarded-For", "198.51.100.11");
		rotating.addHeader("Cookie", "OFFERFLOW_SESSION=different-synthetic-session");
		reject(limiter, rotating);
		assertThat(limiter.trackedSourceCount()).isEqualTo(1);
		var victim = source("192.0.2.1");
		victim.addHeader("X-Forwarded-For", "192.0.2.2");
		limiter.acquire(victim);
		limiter.acquire(victim);
		reject(limiter, victim);
		assertThat(limiter.trackedSourceCount()).isEqualTo(2);
	}

	@Test
	void fullCapacityRejectsNewSourcesWithoutEvictingOrExtendingExistingWindows() {
		var time = new AtomicLong();
		var limiter = limiter(3, Duration.ofSeconds(10), 2, time);
		var first = source("192.0.2.1");
		var second = source("192.0.2.2");
		limiter.acquire(first);
		time.set(Duration.ofSeconds(1).toNanos());
		limiter.acquire(second);
		time.set(Duration.ofSeconds(2).toNanos());
		for (var i = 0; i < 10000; i++) {
			assertThat(reject(limiter, source("198.51." + i / 256 + "." + i % 256)).retryAfterSeconds()).isEqualTo(8);
		}
		assertThat(limiter.trackedSourceCount()).isEqualTo(2);
		limiter.acquire(first);
		limiter.acquire(first);
		assertThat(reject(limiter, first).retryAfterSeconds()).isEqualTo(8);
		limiter.acquire(second);
		limiter.acquire(second);
		assertThat(reject(limiter, second).retryAfterSeconds()).isEqualTo(9);
		time.set(Duration.ofSeconds(10).toNanos());
		limiter.acquire(source("203.0.113.1"));
		assertThat(reject(limiter, second).retryAfterSeconds()).isEqualTo(1);
		assertThat(limiter.trackedSourceCount()).isEqualTo(2);
		time.set(Duration.ofSeconds(11).toNanos());
		limiter.acquire(source("203.0.113.2"));
		assertThat(limiter.trackedSourceCount()).isEqualTo(2);
	}

	@Test
	void concurrentAdmissionIsAtomicForOneSource() throws Exception {
		var limiter = limiter(7, Duration.ofMinutes(1), 4, new AtomicLong());
		var attempts = new ArrayList<MockHttpServletRequest>();
		for (var i = 0; i < 64; i++) attempts.add(source("192.0.2.1"));
		assertThat(concurrentAdmissions(limiter, attempts)).hasSize(7);
		assertThat(limiter.trackedSourceCount()).isEqualTo(1);
		reject(limiter, source("192.0.2.1"));
	}

	@Test
	void concurrentNewSourcesCannotOverfillCapacityOrDisplaceAdmittedSources() throws Exception {
		var limiter = limiter(1, Duration.ofMinutes(1), 4, new AtomicLong());
		var attempts = new ArrayList<MockHttpServletRequest>();
		for (var i = 1; i <= 64; i++) attempts.add(source("192.0.2." + i));
		var admitted = concurrentAdmissions(limiter, attempts);
		assertThat(admitted).hasSize(4);
		assertThat(limiter.trackedSourceCount()).isEqualTo(4);
		admitted.forEach(request -> reject(limiter, request));
	}

	@Test
	void missingTransportAddressesFailExplicitlyWithoutCreatingAFallbackIdentity() {
		var limiter = limiter(1, Duration.ofSeconds(1), 1, new AtomicLong());
		for (var address : new String[] {null, "", " "}) {
			assertThatThrownBy(() -> limiter.acquire(source(address))).isInstanceOf(AuthenticationServiceException.class)
				.hasMessage("Login transport address is unavailable.");
		}
		assertThat(limiter.trackedSourceCount()).isZero();
	}

	private static List<MockHttpServletRequest> concurrentAdmissions(LoginRateLimiter limiter,
			List<MockHttpServletRequest> requests) throws Exception {
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			var ready = new CountDownLatch(requests.size());
			var start = new CountDownLatch(1);
			var pending = requests.stream().map(request -> executor.submit(() -> {
				ready.countDown();
				assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
				try {
					limiter.acquire(request);
					return true;
				} catch (LoginRateLimiter.Rejected rejected) {
					assertThat(rejected.retryAfterSeconds()).isEqualTo(60);
					return false;
				}
			})).toList();
			assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			var admitted = new ArrayList<MockHttpServletRequest>();
			for (var i = 0; i < pending.size(); i++) {
				if (pending.get(i).get(10, TimeUnit.SECONDS)) admitted.add(requests.get(i));
			}
			return admitted;
		}
	}

	private static LoginRateLimiter.Rejected reject(LoginRateLimiter limiter, MockHttpServletRequest request) {
		var rejected = catchThrowableOfType(LoginRateLimiter.Rejected.class, () -> limiter.acquire(request));
		assertThat(rejected).isNotNull();
		return rejected;
	}

	private static LoginRateLimiter limiter(int attempts, Duration window, int sources, AtomicLong time) {
		return new LoginRateLimiter(new LoginRateLimitSettings(attempts, window, sources), time::get);
	}

	private static MockHttpServletRequest source(String address) {
		var request = new MockHttpServletRequest("POST", "/api/auth/login");
		request.setRemoteAddr(address);
		return request;
	}
}
