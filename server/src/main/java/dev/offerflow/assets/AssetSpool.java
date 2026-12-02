package dev.offerflow.assets;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.springframework.http.HttpStatus;
import dev.offerflow.common.AppException;
import dev.offerflow.assets.AssetModels.Digest;

public final class AssetSpool implements AutoCloseable {
	public static final class LengthMismatch extends IOException {
		private static final long serialVersionUID = 1L;
		LengthMismatch() { super("Original length differs from its bounded declaration"); }
	}
	public static final class TransferTimeout extends IOException {
		private static final long serialVersionUID = 1L;
		TransferTimeout() { super("Original transfer exceeded its elapsed-time limit"); }
	}
	private final Path directory;
	private final FileChannel lockChannel;
	private final FileLock lock;
	private final Semaphore slots = new Semaphore(2);
	private final LongSupplier nanoTime;
	private final long limitNanos;

	public AssetSpool(Path base, String role) throws IOException {
		this(base, role, System::nanoTime, java.time.Duration.ofMinutes(2).toNanos());
	}
	AssetSpool(Path base, String role, LongSupplier nanoTime, long limitNanos) throws IOException {
		this.nanoTime = nanoTime; this.limitNanos = limitNanos;
		if (!Set.of("web", "worker").contains(role)) throw new IllegalArgumentException("Unknown spool role");
		directory = base.resolve(role).toAbsolutePath().normalize();
		Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
		if (!directory.equals(directory.toRealPath())) throw new IOException("Spool directory must not be a symbolic link");
		Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
		lockChannel = FileChannel.open(directory.resolve(".lock"), Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE),
			PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		try {
			lock = lockChannel.tryLock();
			if (lock == null) throw new IOException("Another process owns this spool role");
			// A process holding this role's exclusive lock is the only writer, including after a crash.
			try (var files = Files.newDirectoryStream(directory, "asset-*.bin")) {
				for (var file : files) {
					if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unexpected spool entry");
					Files.delete(file);
				}
			}
		} catch (IOException | RuntimeException error) {
			lockChannel.close();
			throw error;
		}
	}

	public File receive(InputStream input, long expectedBytes) throws IOException {
		if (expectedBytes < 1 || expectedBytes > 200_000_000) throw new IllegalArgumentException("Unbounded original");
		if (!slots.tryAcquire()) throw new AppException(HttpStatus.TOO_MANY_REQUESTS, "ASSET_TRANSFER_BUSY", "同时传输的文件过多，请等待当前操作完成。");
		Path path = null;
		try {
			path = Files.createTempFile(directory, "asset-", ".bin",
				PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
			var hash = sha256();
			var started = nanoTime.getAsLong();
			long count = 0;
			try (var output = Files.newOutputStream(path)) {
				var buffer = new byte[64 * 1024];
				int size;
				while (true) {
					if (nanoTime.getAsLong() - started >= limitNanos) throw new TransferTimeout();
					size = input.read(buffer, 0, (int) Math.min(buffer.length, expectedBytes - count + 1));
					if (nanoTime.getAsLong() - started >= limitNanos) throw new TransferTimeout();
					if (size == -1) break;
					count += size;
					if (count > expectedBytes) throw new LengthMismatch();
					hash.update(buffer, 0, size);
					output.write(buffer, 0, size);
				}
			}
			if (count != expectedBytes) throw new LengthMismatch();
			return new File(path, new Digest(HexFormat.of().formatHex(hash.digest()), count));
		} catch (IOException | RuntimeException error) {
			try { if (path != null) Files.deleteIfExists(path); }
			catch (IOException cleanup) { error.addSuppressed(cleanup); }
			slots.release();
			throw error;
		}
	}

	private static MessageDigest sha256() {
		try { return MessageDigest.getInstance("SHA-256"); }
		catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
	}

	public final class File implements AutoCloseable {
		private final Path path;
		private final Digest digest;
		private final AtomicBoolean closed = new AtomicBoolean();
		private File(Path path, Digest digest) { this.path = path; this.digest = digest; }
		public Path path() { return path; }
		public Digest digest() { return digest; }
		@Override public void close() throws IOException {
			if (!closed.compareAndSet(false, true)) return;
			try { Files.delete(path); }
			finally { slots.release(); }
		}
	}

	@Override public void close() throws IOException {
		try { lock.release(); }
		finally { lockChannel.close(); }
	}
}
