package dev.offerflow.assets;

import java.time.Instant;
import java.util.UUID;
import jakarta.validation.constraints.*;
import dev.offerflow.jobs.JobModels.JobView;

public final class AssetModels {
	private AssetModels() {}

	public enum Kind { AUDIO, IMAGE, PDF }
	public enum UploadState { WAITING, RECEIVING, STORING, STORED, FAILED }
	public enum UploadFailure { READ_FAILED, LENGTH_MISMATCH, REMOTE_UNKNOWN, REMOTE_REJECTED }
	public enum Purpose { VERIFY, CLEANUP }
	public enum State {
		WAITING_UPLOAD, UPLOADING, UPLOAD_FAILED, UPLOAD_EXPIRED, WAITING_CONFIRMATION,
		QUEUED, VERIFYING, RETRY_WAIT, READY, REJECTED, FAILED, DELETING, DELETE_FAILED, DELETED
	}
	public enum Problem {
		TYPE_MISMATCH, CORRUPT_MEDIA, LIMIT_EXCEEDED, ENCRYPTED_PDF, FILE_CHANGED,
		DISPATCH_FAILED, EXECUTION_FAILED, INPUT_UNAVAILABLE
	}
	public enum Format {
		MP3(Kind.AUDIO, "audio/mpeg"), M4A(Kind.AUDIO, "audio/mp4"), WAV(Kind.AUDIO, "audio/wav"),
		PNG(Kind.IMAGE, "image/png"), JPEG(Kind.IMAGE, "image/jpeg"), PDF(Kind.PDF, "application/pdf");
		private final Kind kind;
		private final String contentType;
		Format(Kind kind, String contentType) { this.kind = kind; this.contentType = contentType; }
		public Kind kind() { return kind; }
		public String contentType() { return contentType; }
	}

	public record Initialize(
		@NotNull UUID applicationId, @NotNull UUID interviewId,
		@NotBlank @Size(max = 200) String fileName, @Size(max = 100) String declaredContentType,
		@NotNull Kind kind, @Min(1) @Max(200000000) long bytes) {}
	public record VersionInput(@NotNull @Min(0) Long version) {}
	public record Digest(@NotNull @Pattern(regexp = "[0-9a-f]{64}") String sha256, @Min(1) long bytes) {}
	public record Row(UUID id, UUID ownerId, UUID applicationId, UUID interviewId, String fileName,
		String declaredContentType, Kind kind, long expectedBytes, String objectKey, UploadState uploadState,
		UUID uploadToken, String sha256, Long receivedBytes, UploadFailure uploadFailure, UUID verificationJobId,
		UUID cleanupJobId, Instant deleteRequestedAt, long version, Instant createdAt, Instant updatedAt, Instant uploadExpiresAt,
		Instant derivedPurgedAt) {}
	public record Run(UUID id, UUID ownerId, UUID assetId, Purpose purpose, int runNumber, UUID jobId, Instant createdAt) {}
	public record JobInput(UUID assetId, UUID runId, Purpose purpose, String sha256, long bytes) {}
	public record Source(Row asset, Run run) {}

	public record Media(Format format, String sha256, long bytes, Long durationMillis, Integer width, Integer height, Integer pages) {}
	public record Verification(UUID assetId, String sha256, boolean valid, Problem problem, Media media) {}
	public record Cleanup(UUID assetId, String strategy, Long retainedBytes, boolean markerPresent) {}
	public record DerivedCleanup(UUID assetId, String strategy, Instant purgedAt) {}
	public record DeletionProgress(boolean originalErased, boolean derivedPurged, Instant derivedPurgedAt) {}
	public record View(UUID id, UUID applicationId, UUID interviewId, String fileName, String declaredContentType,
		Kind kind, long bytes, State state, long version, Instant createdAt, Instant updatedAt, Instant uploadExpiresAt,
		Instant deleteRequestedAt, UploadFailure uploadFailure, Problem problem, Media media,
		JobView verification, JobView cleanup, boolean canConfirm, boolean canRetry, boolean canDownload, boolean canRecoverUpload,
		DeletionProgress deletion) {}
}
