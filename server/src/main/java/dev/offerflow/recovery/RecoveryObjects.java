package dev.offerflow.recovery;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetSettings;
import dev.offerflow.assets.OriginalStore;

@Service
@ConditionalOnProperty(name = {"offerflow.recovery.command", "offerflow.assets.enabled"}, havingValue = "true")
public class RecoveryObjects {
	public record Original(UUID assetId, UUID ownerId, String sha256, long bytes, boolean deleted) {
		public Original {
			if (assetId == null || ownerId == null || (deleted ? sha256 != null || bytes != 0
					: sha256 == null || !sha256.matches("[0-9a-f]{64}") || bytes < 1 || bytes > 200_000_000)) {
				throw new IllegalArgumentException("Invalid backup original.");
			}
		}
		String key() { return OriginalStore.objectKey(ownerId, assetId); }
	}
	public record Manifest(String format, UUID instanceId, UUID backupId, String bucket, List<Original> originals) {
		public Manifest { originals = List.copyOf(originals); }
		String backupKey(Original original) { return "recovery/" + instanceId + "/" + backupId + "/" + original.key(); }
	}
	public record Restored(UUID operation, long copied, long deleted, boolean alreadyVerified) {}
	private final RecoveryJournal journal;
	private final RecoveryAdmin admin;
	private final JdbcTemplate jdbc;
	private final S3Client s3;
	private final String bucket;
	private final JsonMapper json;
	private final OriginalStore originals;

	public RecoveryObjects(RecoveryJournal journal, RecoveryAdmin admin, DataSource dataSource, S3Client s3,
			AssetSettings settings, JsonMapper json, OriginalStore originals) {
		this.journal = journal; this.admin = admin; this.jdbc = new JdbcTemplate(dataSource);
		this.s3 = s3; this.bucket = settings.bucket(); this.json = json;
		this.originals = originals;
	}

	public Manifest snapshot(UUID backup) throws IOException {
		var state = journal.state();
		RecoveryAdmin.requireOperation(state, "BACKUP", backup);
		admin.requireQuiescent();
		admin.requireSettled();
		originals.checkBucket(false);
		var manifest = new Manifest("offerflow-originals-v1", state.instanceId(), backup, bucket, catalog());
		for (var original : manifest.originals()) {
			if (original.deleted()) {
				if (!journal.deleted(original.ownerId(), original.assetId())) throw new RecoveryJournal.Blocked();
				continue;
			}
			copy(original.key(), manifest.backupKey(original), original);
		}
		RecoveryAdmin.requireOperation(journal.state(), "BACKUP", backup);
		return manifest;
	}

	public Restored restore(UUID operation, byte[] bytes) throws IOException {
		var state = journal.state();
		RecoveryAdmin.requireOperation(state, "RESTORING", operation);
		admin.requireQuiescent();
		var backup = admin.backup(state.backupId());
		var digest = digest(bytes);
		if (!backup.objectsSha256().equals(digest)) throw new RecoveryJournal.Blocked();
		var manifest = json.readValue(bytes, Manifest.class);
		if (!"offerflow-originals-v1".equals(manifest.format()) || !state.instanceId().equals(manifest.instanceId())
				|| !state.backupId().equals(manifest.backupId()) || !bucket.equals(manifest.bucket())) throw new RecoveryJournal.Blocked();
		if (digest.equals(state.restoredObjectsSha256())) return new Restored(operation, 0, 0, true);
		originals.checkBucket(false);
		var binding = journal.binding();
		if (!state.instanceId().equals(binding.instanceId()) || !journal.journalSchema().equals(binding.journalSchema())
				|| binding.sequence() != backup.sequence() || binding.generation() != backup.generation()
				|| !manifest.originals().equals(catalog())) throw new RecoveryJournal.Blocked();
		long copied = 0, deleted = 0;
		for (var original : manifest.originals()) {
			if (journal.deleted(original.ownerId(), original.assetId())) {
				deleted++;
				continue;
			}
			if (original.deleted()) throw new RecoveryJournal.Blocked();
			var existing = head(original.key());
			if (existing != null && existing.metadata().containsKey(OriginalStore.DELETION_METADATA)) {
				throw new RecoveryJournal.Blocked();
			}
			copy(manifest.backupKey(original), original.key(), original);
			copied++;
		}
		admin.objectsRestored(operation, digest);
		return new Restored(operation, copied, deleted, false);
	}

	private List<Original> catalog() {
		var originals = new ArrayList<Original>();
		var after = "";
		while (true) {
			var page = jdbc.query("""
				SELECT id,owner_id,object_key,sha256,expected_bytes,received_bytes,delete_requested_at,upload_state
				FROM assets WHERE id>? ORDER BY id LIMIT 100
				""", (row, index) -> {
					var asset = UUID.fromString(row.getString(1));
					var owner = UUID.fromString(row.getString(2));
					if (!OriginalStore.objectKey(owner, asset).equals(row.getString(3))) throw new RecoveryJournal.Blocked();
					var deleted = row.getTimestamp(7) != null;
					if (!deleted && (!"STORED".equals(row.getString(8)) || row.getObject(6) == null
							|| row.getLong(5) != row.getLong(6))) throw new RecoveryJournal.Blocked();
					return new Original(asset, owner, deleted ? null : row.getString(4), deleted ? 0 : row.getLong(5), deleted);
				}, after);
			if (page.isEmpty()) return List.copyOf(originals);
			originals.addAll(page);
			after = page.getLast().assetId().toString();
		}
	}

	private void copy(String source, String destination, Original original) throws IOException {
		var etag = verify(source, original);
		// Copy within the private store; only bounded hash streams, never original files, reach this process.
		s3.copyObject(request -> request.bucket(bucket).key(destination).copySource(bucket + "/" + source)
			.copySourceIfMatch(etag).metadataDirective(MetadataDirective.COPY));
		verify(destination, original);
	}

	private String verify(String key, Original original) throws IOException {
		try (var input = s3.getObject(request -> request.bucket(bucket).key(key))) {
			try {
				if (input.response().contentLength() != original.bytes()
						|| !original.sha256().equals(input.response().metadata().get("sha256"))) {
					throw new IOException("Backup original length or digest metadata changed.");
				}
				var hash = sha256();
				var buffer = new byte[64 * 1024];
				var started = System.nanoTime();
				long count = 0;
				int size;
				while (true) {
					if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Original verification was interrupted.");
					if (System.nanoTime() - started > java.time.Duration.ofMinutes(2).toNanos()) {
						throw new IOException("Original verification exceeded its elapsed-time limit.");
					}
					size = input.read(buffer, 0, (int) Math.min(buffer.length, original.bytes() - count + 1));
					if (size == -1) break;
					count += size;
					if (count > original.bytes()) throw new IOException("Backup original exceeds its declared length.");
					hash.update(buffer, 0, size);
				}
				if (count != original.bytes() || !original.sha256().equals(HexFormat.of().formatHex(hash.digest()))) {
					throw new IOException("Backup original bytes do not match the accepted digest.");
				}
				return input.response().eTag();
			} catch (IOException | RuntimeException failure) {
				input.abort();
				throw failure;
			}
		}
	}

	private HeadObjectResponse head(String key) {
		try { return s3.headObject(request -> request.bucket(bucket).key(key)); }
		catch (S3Exception missing) { if (missing.statusCode() == 404) return null; throw missing; }
	}
	static String digest(byte[] bytes) { return HexFormat.of().formatHex(sha256().digest(bytes)); }
	private static MessageDigest sha256() {
		try { return MessageDigest.getInstance("SHA-256"); }
		catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
	}
}
