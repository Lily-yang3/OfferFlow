package dev.offerflow.assets;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import dev.offerflow.assets.AssetModels.*;

public final class OriginalStore {
	public static final class ChangedOriginal extends IOException {
		private static final long serialVersionUID = 1L;
		ChangedOriginal() { super("Original does not match the accepted digest"); }
	}
	public static final String DELETION_METADATA = "offerflow-deleted";
	private static final Map<String, String> MARKER = Map.of(DELETION_METADATA, "permanent-empty-v1");
	private final S3Client s3;
	private final String bucket;
	private final AssetSpool spool;

	public OriginalStore(S3Client s3, String bucket, AssetSpool spool) {
		this.s3 = s3; this.bucket = bucket; this.spool = spool;
	}

	public void checkBucket() { checkBucket(true); }

	public void checkBucket(boolean createMissing) {
		try { s3.headBucket(b -> b.bucket(bucket)); }
		catch (S3Exception missing) {
			if (missing.statusCode() != 404 || !createMissing) throw missing;
			s3.createBucket(b -> b.bucket(bucket));
		}
		if (s3.getBucketVersioning(b -> b.bucket(bucket)).status() != null) {
			throw new IllegalStateException("Original bucket must never have been versioned");
		}
		try {
			s3.getBucketLifecycleConfiguration(b -> b.bucket(bucket));
			throw new IllegalStateException("Original bucket must not expire permanent deletion markers");
		} catch (S3Exception missing) {
			if (!"NoSuchLifecycleConfiguration".equals(missing.awsErrorDetails().errorCode())) throw missing;
		}
		try {
			s3.getBucketPolicy(b -> b.bucket(bucket));
			throw new IllegalStateException("This private original bucket must not have a bucket policy");
		} catch (S3Exception missing) {
			if (!"NoSuchBucketPolicy".equals(missing.awsErrorDetails().errorCode())) throw missing;
		}
	}

	public void create(Row row, Path file) {
		s3.putObject(PutObjectRequest.builder().bucket(bucket).key(row.objectKey())
			.ifNoneMatch("*").contentLength(row.receivedBytes()).contentType("application/octet-stream")
			.metadata(Map.of("sha256", row.sha256())).build(), RequestBody.fromFile(file));
	}

	public AssetSpool.File verified(Row row) throws IOException {
		return verified(row, null);
	}

	public AssetSpool.File verified(Row row, Duration maximumTime) throws IOException {
		if (maximumTime != null && (maximumTime.isNegative() || maximumTime.isZero() || maximumTime.compareTo(Duration.ofSeconds(30)) > 0)) {
			throw new IllegalArgumentException("Invalid bounded original read");
		}
		var reader = Thread.currentThread();
		var started = System.nanoTime();
		try (var input = s3.getObject(b -> {
			b.bucket(bucket).key(row.objectKey());
			if (maximumTime != null) b.overrideConfiguration(c -> c.apiCallTimeout(maximumTime).apiCallAttemptTimeout(maximumTime));
		}); var watcher = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("offerflow-original-bound").factory())) {
			var expired = new AtomicBoolean();
			var deadline = maximumTime == null ? null : watcher.scheduleWithFixedDelay(() -> {
				if (reader.isInterrupted() || System.nanoTime() - started >= maximumTime.toNanos()) {
					expired.set(true);
					input.abort();
				}
			}, 0, 50, TimeUnit.MILLISECONDS);
			try {
				if (input.response().contentLength() != row.expectedBytes()
						|| !row.sha256().equals(input.response().metadata().get("sha256"))) {
					input.abort();
					throw new ChangedOriginal();
				}
				var file = spool.receive(input, row.expectedBytes());
				if (expired.get() || maximumTime != null && (reader.isInterrupted() || System.nanoTime() - started >= maximumTime.toNanos())) {
					file.close();
					throw new AssetSpool.TransferTimeout();
				}
				if (!file.digest().sha256().equals(row.sha256())) {
					file.close();
					throw new ChangedOriginal();
				}
				return file;
			} catch (IOException | RuntimeException rejected) {
				input.abort();
				throw rejected;
			} finally { if (deadline != null) deadline.cancel(false); }
		} catch (NoSuchKeyException missing) {
			throw new ChangedOriginal();
		} catch (AssetSpool.LengthMismatch changed) {
			throw new ChangedOriginal();
		}
	}

	public Cleanup erase(Row row) {
		return erase(row.id(), row.objectKey());
	}

	public Cleanup eraseRecorded(UUID owner, UUID asset) {
		return erase(asset, objectKey(owner, asset));
	}

	public static String objectKey(UUID owner, UUID asset) { return "originals/" + owner + "/" + asset; }

	private Cleanup erase(UUID asset, String key) {
		// Never delete this key: a later conditional upload must encounter a permanent empty object.
		s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentLength(0L)
			.contentType("application/octet-stream").metadata(MARKER).build(), RequestBody.empty());
		var proof = s3.headObject(b -> b.bucket(bucket).key(key));
		if (proof.contentLength() != 0 || !proof.metadata().equals(MARKER)) throw new IllegalStateException("Deletion barrier is not durable");
		return new Cleanup(asset, UploadPolicy.CLEANUP_STRATEGY, proof.contentLength(), true);
	}
}
