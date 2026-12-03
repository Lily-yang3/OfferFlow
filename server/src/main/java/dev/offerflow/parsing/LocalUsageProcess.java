package dev.offerflow.parsing;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;

@Component
public final class LocalUsageProcess implements AutoCloseable {
	public record Proof(UUID token, long processId, Instant startedAt) {}
	private final Path directory;
	private final JsonMapper json;
	private Proof own;
	private FileChannel channel;
	private FileLock lock;
	public LocalUsageProcess(@Value("${offerflow.usage.proof-directory:.cache/usage-proofs}") String directory, JsonMapper json) {
		this.directory = Path.of(directory).toAbsolutePath().normalize(); this.json = json;
	}

	public synchronized UUID token() {
		if (own != null) return own.token();
		try {
			Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
			if (!directory.equals(directory.toRealPath())) throw new IOException("Local process proof directory is not a real private directory");
			Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
			var handle = ProcessHandle.current();
			var proof = new Proof(UUID.randomUUID(), handle.pid(), handle.info().startInstant().orElseThrow());
			channel = FileChannel.open(path(proof.token()), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE,
				LinkOption.NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
			lock = channel.tryLock();
			if (lock == null) throw new IOException("Local process proof is already held");
			var bytes = ByteBuffer.wrap(json.writeValueAsBytes(proof));
			while (bytes.hasRemaining()) channel.write(bytes);
			channel.force(true);
			own = proof;
			return proof.token();
		} catch (IOException | RuntimeException failure) {
			try { close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
			throw new IllegalStateException("Cannot establish local invocation termination proof; new calls are refused", failure);
		}
	}

	public Proof terminated(UUID token) {
		var file = path(token);
		try {
			if (!directory.equals(directory.toRealPath()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
					|| Files.size(file) > 1024 || !Files.getOwner(directory).equals(Files.getOwner(file))) throw unavailable();
			try (var other = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
				try (var released = other.tryLock()) {
					if (released == null) throw active();
					var buffer = ByteBuffer.allocate(1025);
					while (other.read(buffer) > 0) if (!buffer.hasRemaining()) throw unavailable();
					buffer.flip();
					var bytes = new byte[buffer.remaining()]; buffer.get(bytes);
					var proof = json.readValue(bytes, Proof.class);
					if (!token.equals(proof.token()) || proof.processId() <= 0 || proof.startedAt() == null) throw unavailable();
					var process = ProcessHandle.of(proof.processId());
					if (process.isPresent() && process.get().isAlive()) {
						var start = process.get().info().startInstant();
						if (start.isEmpty() || start.get().equals(proof.startedAt())) throw active();
					}
					return proof;
				} catch (OverlappingFileLockException heldHere) { throw active(); }
			}
		} catch (IOException | tools.jackson.core.JacksonException unavailable) {
			throw unavailable();
		}
	}
	private Path path(UUID token) { return directory.resolve(token + ".json"); }
	private static AppException unavailable() { return new AppException(HttpStatus.CONFLICT, "USAGE_TERMINATION_UNPROVEN", "No trustworthy local process termination proof is available; the slot remains held."); }
	private static AppException active() { return new AppException(HttpStatus.CONFLICT, "USAGE_PROCESS_ACTIVE", "The original local process may still be executing; its slot cannot be recovered."); }
	@PreDestroy
	@Override public synchronized void close() throws IOException {
		try { if (lock != null && lock.isValid()) lock.release(); }
		finally { if (channel != null) channel.close(); }
	}
}
