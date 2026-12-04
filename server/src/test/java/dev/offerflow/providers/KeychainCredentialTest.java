package dev.offerflow.providers;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class KeychainCredentialTest {
	@Test void absentApprovalOrARevokedFenceNeverStartsTheCredentialProcess() throws Exception {
		var starter = mock(KeychainCredential.Starter.class);
		var reader = new KeychainCredential(starter);
		assertThatExceptionOfType(KeychainCredential.Failure.class).isThrownBy(() -> reader.read(false, new ProviderCall(() -> {})))
			.satisfies(failure -> assertThat(failure.reason()).isEqualTo(KeychainCredential.Reason.NOT_AUTHORIZED));
		assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> reader.read(true,
			new ProviderCall(() -> { throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE); })));
		verifyNoInteractions(starter);
	}

	@Test void onlyTheCommandTerminatorIsRemovedAndInvalidBytesAreRejectedInsteadOfTrimmed() throws Exception {
		var value = "synthetic-credential-not-real";
		assertThat(new KeychainCredential(() -> completed(value + "\n", 0)).read(true, new ProviderCall(() -> {}))).isEqualTo(value);
		assertThat(new KeychainCredential(() -> completed(value, 0)).read(true, new ProviderCall(() -> {}))).isEqualTo(value);
		assertThat(new KeychainCredential(() -> completed("x".repeat(4096) + "\n", 0)).read(true, new ProviderCall(() -> {}))).hasSize(4096);
		for (var invalid : new String[]{value + " ", " " + value, value + "\n\n", value + "\r\n", "short", "x".repeat(4097)}) {
			assertThatExceptionOfType(KeychainCredential.Failure.class).isThrownBy(() ->
				new KeychainCredential(() -> completed(invalid, 0)).read(true, new ProviderCall(() -> {})))
				.satisfies(failure -> {
					assertThat(failure.reason()).isEqualTo(KeychainCredential.Reason.INVALID_VALUE);
					assertThat(failure.getMessage()).isEqualTo("INVALID_VALUE");
					assertThat(failure.getCause()).isNull();
				});
		}
	}

	@Test void unavailableMissingAndDeniedReadsExposeOnlySafeReasonsWithoutNativeOutputOrCauses() throws Exception {
		for (var code : new int[]{44, 36, 1}) {
			assertThatExceptionOfType(KeychainCredential.Failure.class).isThrownBy(() ->
				new KeychainCredential(() -> completed("synthetic-sensitive-output", code)).read(true, new ProviderCall(() -> {})))
				.satisfies(failure -> {
					assertThat(failure.reason()).isEqualTo(code == 44 ? KeychainCredential.Reason.NOT_FOUND : KeychainCredential.Reason.ACCESS_DENIED);
					assertThat(failure.getMessage()).doesNotContain("synthetic-sensitive-output");
					assertThat(failure.getCause()).isNull();
				});
		}
		assertThatExceptionOfType(KeychainCredential.Failure.class).isThrownBy(() ->
			new KeychainCredential(() -> { throw new IOException("synthetic-sensitive-native-error"); }).read(true, new ProviderCall(() -> {})))
			.withMessage("UNAVAILABLE").withNoCause();
	}

	@Test void aFenceRevokedDuringReadingPreventsReturningTheValue() throws Exception {
		var checks = new AtomicInteger();
		var call = new ProviderCall(() -> {
			if (checks.incrementAndGet() > 1) throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE);
		});
		assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
			new KeychainCredential(() -> completed("synthetic-credential-not-real", 0)).read(true, call))
			.satisfies(failure -> assertThat(call.failureCharge(failure.chargedMicros())).isZero());
		assertThat(checks).hasValue(2);
	}

	@Test void timedOutFakeProcessIsStoppedAndItsReaderUnblocksWithoutAnySystemKeychainAccess() throws Exception {
		var release = new CountDownLatch(1);
		var finished = new CountDownLatch(1);
		var alive = new AtomicBoolean(true);
		var process = mock(Process.class);
		var stream = new InputStream() {
			@Override public int read() throws IOException {
				try { release.await(); return -1; }
				catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IOException("synthetic read stopped"); }
				finally { finished.countDown(); }
			}
		};
		when(process.getInputStream()).thenReturn(stream);
		when(process.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
		when(process.isAlive()).thenAnswer(call -> alive.get());
		when(process.destroyForcibly()).thenAnswer(call -> { alive.set(false); release.countDown(); return process; });
		when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenAnswer(call -> !alive.get());
		var call = new ProviderCall(200, () -> {});
		assertThatExceptionOfType(KeychainCredential.Failure.class).isThrownBy(() ->
			new KeychainCredential(() -> process).read(true, call))
			.satisfies(failure -> assertThat(failure.reason()).isEqualTo(KeychainCredential.Reason.TIMED_OUT));
		verify(process).destroyForcibly();
		assertThat(finished.await(1, TimeUnit.SECONDS)).isTrue();
		assertThat(alive).isFalse();
		assertThat(call.failureCharge(null)).isZero();
	}

	@Test void blockedNativePipeCleanupCannotHoldTheCallerBeyondItsDeadline() throws Exception {
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var finished = new CountDownLatch(1);
		var stream = new ByteArrayInputStream("synthetic-credential-not-real\n".getBytes(StandardCharsets.US_ASCII)) {
			@Override public void close() {
				entered.countDown();
				boolean interrupted = false;
				try {
					while (release.getCount() != 0) {
						try { release.await(); }
						catch (InterruptedException stopped) { interrupted = true; }
					}
				} finally {
					if (interrupted) Thread.currentThread().interrupt();
					finished.countDown();
				}
			}
		};
		try {
			assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
				assertThatExceptionOfType(KeychainCredential.Failure.class).isThrownBy(() ->
					new KeychainCredential(() -> completed(stream, 0)).read(true, new ProviderCall(200, () -> {})))
					.withMessage("TIMED_OUT"));
			assertThat(entered.getCount()).isZero();
			assertThat(finished.getCount()).isEqualTo(1);
		} finally {
			release.countDown();
			assertThat(finished.await(1, TimeUnit.SECONDS)).isTrue();
		}
	}

	private static Process completed(String output, int exitCode) {
		return completed(new ByteArrayInputStream(output.getBytes(StandardCharsets.US_ASCII)), exitCode);
	}

	private static Process completed(InputStream stream, int exitCode) {
		return new Process() {
			@Override public InputStream getInputStream() { return stream; }
			@Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
			@Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
			@Override public int waitFor() { return exitCode; }
			@Override public boolean waitFor(long timeout, TimeUnit unit) { return true; }
			@Override public int exitValue() { return exitCode; }
			@Override public boolean isAlive() { return false; }
			@Override public void destroy() {}
		};
	}
}
