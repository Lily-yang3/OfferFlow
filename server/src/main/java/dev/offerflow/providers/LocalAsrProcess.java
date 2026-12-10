package dev.offerflow.providers;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import dev.offerflow.providers.ProviderFailure.Problem;

final class LocalAsrProcess {
	static final int MAX_OUTPUT = 65_536;
	private static final Logger log = LoggerFactory.getLogger(LocalAsrProcess.class);

	byte[] invoke(Path executable, List<String> arguments, ProviderCall call) {
		call.check();
		var command = new ArrayList<String>();
		command.add(executable.toString()); command.addAll(arguments);
		command.add(Long.toString(ProcessHandle.current().pid()));
		Process child;
		try {
			var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
			builder.environment().clear();
			builder.environment().put("PATH", "/usr/bin:/bin");
			builder.environment().put("HOME", System.getProperty("user.home"));
			child = builder.start();
		} catch (IOException unavailable) { throw new ProviderFailure(Problem.DISABLED, 0L); }
		log.atInfo().addKeyValue("event", "local_asr_process_started").addKeyValue("operation", arguments.getFirst())
			.addKeyValue("pid", child.pid()).log("Native file processing; no provider credentials are inherited");
		try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
			var output = readers.submit(() -> child.getInputStream().readNBytes(MAX_OUTPUT + 1));
			try {
				child.getOutputStream().close();
				while (!child.waitFor(Math.min(100, call.remainingMillis()), TimeUnit.MILLISECONDS)) {
					call.check();
					if (output.isDone() && output.get().length > MAX_OUTPUT) throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L);
				}
				call.check();
				if (child.exitValue() != 0) throw new ProviderFailure(switch (child.exitValue()) {
					case 65 -> Problem.UNSUPPORTED_MEDIA;
					case 66 -> Problem.DISABLED;
					case 68 -> Problem.TIMEOUT_UNKNOWN;
					case 69 -> Problem.SOURCE_UNAVAILABLE;
					default -> Problem.INVALID_RESPONSE;
				}, 0L);
				var bytes = output.get(call.remainingMillis(), TimeUnit.MILLISECONDS);
				if (bytes.length == 0 || bytes.length > MAX_OUTPUT) throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L);
				return bytes;
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN, 0L);
			} catch (TimeoutException timeout) { throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN, 0L); }
			catch (ExecutionException invalidOutput) { throw new ProviderFailure(Problem.INVALID_RESPONSE, 0L); }
			catch (IOException unavailable) { throw new ProviderFailure(Problem.SOURCE_UNAVAILABLE, 0L); }
			finally {
				boolean interrupted = Thread.interrupted();
				boolean exited = false;
				child.descendants().forEach(ProcessHandle::destroyForcibly);
				child.destroyForcibly();
				try {
					long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
					while (System.nanoTime() < until && child.isAlive()) {
						try { child.waitFor(20, TimeUnit.MILLISECONDS); }
						catch (InterruptedException signal) { interrupted = true; }
					}
					exited = !child.isAlive();
					child.getInputStream().close();
				} catch (IOException unavailable) { throw new IllegalStateException("Local ASR output pipe did not close", unavailable); }
				finally {
					output.cancel(true);
					if (interrupted) Thread.currentThread().interrupt();
					log.atInfo().addKeyValue("event", "local_asr_process_stopped").addKeyValue("pid", child.pid())
						.addKeyValue("exit_confirmed", exited).log("Native invocation cleanup");
				}
				if (!exited) throw new IllegalStateException("Local ASR child exit is unconfirmed");
			}
		}
	}
}
