package dev.offerflow.providers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class KeychainCredential {
	private static final Logger log = LoggerFactory.getLogger(KeychainCredential.class);
	static final String SERVICE = "OfferFlow-DMXAPI";
	static final String ACCOUNT = "offerflow";
	static final int MAX_BYTES = 4096;
	static final List<String> COMMAND = List.of("/usr/bin/security", "find-generic-password",
		"-s", SERVICE, "-a", ACCOUNT, "-w");
	enum Reason { NOT_AUTHORIZED, NOT_FOUND, ACCESS_DENIED, TIMED_OUT, INVALID_VALUE, UNAVAILABLE }
	static final class Failure extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final Reason reason;
		Failure(Reason reason) { super(reason.name()); this.reason = reason; }
		Reason reason() { return reason; }
	}
	@FunctionalInterface interface Starter { Process start() throws IOException; }
	private final Starter starter;

	KeychainCredential(Starter starter) { this.starter = starter; }
	static KeychainCredential system() {
		return new KeychainCredential(() -> {
			if (!System.getProperty("os.name", "").startsWith("Mac")) throw new Failure(Reason.UNAVAILABLE);
			var command = new ProcessBuilder(COMMAND).redirectError(ProcessBuilder.Redirect.DISCARD);
			command.environment().clear();
			return command.start();
		});
	}

	String read(boolean explicitlyApproved, ProviderCall call) {
		if (!explicitlyApproved) throw new Failure(Reason.NOT_AUTHORIZED);
		call.check();
		var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(5000, call.remainingMillis()));
		Process process;
		try { process = starter.start(); }
		catch (IOException unavailable) { throw new Failure(Reason.UNAVAILABLE); }
		var readers = Executors.newVirtualThreadPerTaskExecutor();
		try {
			var read = readers.submit(() -> consume(process, deadline));
			try {
				var value = read.get(remaining(deadline), TimeUnit.MILLISECONDS);
				call.check();
				return value;
			} catch (TimeoutException timeout) { throw new Failure(Reason.TIMED_OUT); }
			catch (ExecutionException unavailable) {
				if (unavailable.getCause() instanceof Failure failure) throw failure;
				throw new Failure(Reason.UNAVAILABLE);
			}
			catch (InterruptedException stopped) {
				Thread.currentThread().interrupt();
				throw new Failure(Reason.UNAVAILABLE);
			} finally {
				if (process.isAlive()) {
					process.destroyForcibly();
					try {
						if (!process.waitFor(250, TimeUnit.MILLISECONDS)) cleanupUnconfirmed();
					} catch (InterruptedException stopped) {
						Thread.currentThread().interrupt();
						cleanupUnconfirmed();
					}
				}
				read.cancel(true);
			}
		} finally {
			readers.shutdownNow();
		}
	}

	private static String consume(Process process, long deadline) throws IOException, InterruptedException {
		byte[] bytes = null;
		try {
			bytes = process.getInputStream().readNBytes(MAX_BYTES + 2);
			if (bytes.length > MAX_BYTES + 1) throw new Failure(Reason.INVALID_VALUE);
			if (!process.waitFor(remaining(deadline), TimeUnit.MILLISECONDS)) throw new Failure(Reason.TIMED_OUT);
			if (process.exitValue() != 0) throw new Failure(process.exitValue() == 44 ? Reason.NOT_FOUND : Reason.ACCESS_DENIED);
			var length = bytes.length;
			if (length > 0 && bytes[length - 1] == '\n') length--;
			if (length < 8 || length > MAX_BYTES) throw new Failure(Reason.INVALID_VALUE);
			for (int index = 0; index < length; index++) {
				if (bytes[index] < 0x21 || bytes[index] > 0x7e) throw new Failure(Reason.INVALID_VALUE);
			}
			return new String(bytes, 0, length, StandardCharsets.US_ASCII);
		} finally {
			if (bytes != null) Arrays.fill(bytes, (byte) 0);
			// Native pipe close can block too; keep it off the bounded caller.
			for (var stream : List.of(process.getInputStream(), process.getOutputStream())) {
				try { stream.close(); }
				catch (IOException unavailable) {
					log.atWarn().addKeyValue("event", "credential_reader_cleanup_failed")
						.log("The owned credential reader stream could not be closed; no output was logged.");
				}
			}
		}
	}

	private static long remaining(long deadline) {
		var nanos = deadline - System.nanoTime();
		if (nanos <= 0) throw new Failure(Reason.TIMED_OUT);
		return Math.max(1, TimeUnit.NANOSECONDS.toMillis(nanos));
	}
	private static void cleanupUnconfirmed() {
		log.atWarn().addKeyValue("event", "credential_process_exit_unconfirmed")
			.log("The owned credential process was asked to stop, but its exit was not confirmed within the cleanup bound.");
	}
}
