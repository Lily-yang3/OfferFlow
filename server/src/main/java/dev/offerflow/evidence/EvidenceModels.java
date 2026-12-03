package dev.offerflow.evidence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.*;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.providers.ProviderChoice;

public final class EvidenceModels {
	private EvidenceModels() {}

	public enum ChangeKind { PARSE_IMPORT, MANUAL_EDIT }
	public record Import(@NotNull UUID parseId, @NotNull @Min(0) Long assetVersion,
		@NotNull @Min(0) Long parseJobVersion, @NotNull @Min(0) Long documentVersion,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean demoAcknowledged,
		@JsonInclude(JsonInclude.Include.NON_NULL) @AssertTrue Boolean sourceAcknowledged) {
		public Import(UUID parseId, Long assetVersion, Long parseJobVersion, Long documentVersion, Boolean demoAcknowledged) {
			this(parseId, assetVersion, parseJobVersion, documentVersion, demoAcknowledged, null);
		}
		@JsonIgnore @AssertTrue public boolean isSourceAcknowledged() {
			return ProviderChoice.acknowledged(null, demoAcknowledged, sourceAcknowledged)
				|| ProviderChoice.acknowledged(ProviderChoice.OPENAI, demoAcknowledged, sourceAcknowledged);
		}
	}
	public record Edit(@NotNull @Min(1) Long documentVersion, @NotNull @Size(max = 2000) String text,
		@NotNull Boolean unrecognized, @NotBlank @Size(max = 500) String reason) {}

	public record DocumentRow(UUID id, UUID ownerId, UUID assetId, long version, Instant createdAt, Instant updatedAt) {}
	public record RevisionRow(UUID id, UUID ownerId, UUID documentId, UUID assetId, UUID parseId, long version,
		UUID previousId, long sourceVersion, String sourceSha256, String processorVersion, boolean simulated,
		String checkpointSha256, String contentSha256, ChangeKind changeKind, String reason, Instant createdAt) {}
	public record FragmentRow(UUID id, UUID ownerId, UUID documentId, UUID assetId, UUID parseId,
		String segmentId, int position, Long startMillis, Long endMillis, Integer page) {}
	public record Body(UUID id, int position, String text, boolean unrecognized) {}
	public record HitRow(UUID id, UUID assetId, UUID revisionId, Instant createdAt) {}

	public record Locator(boolean available, String reason) {}
	public record Fragment(UUID id, int position, String text, boolean unrecognized, Locator locator) {}
	public record Revision(UUID id, long version, UUID parseId, UUID previousId, long sourceVersion,
		String sourceSha256, String processorVersion, boolean simulated, String checkpointSha256,
		String contentSha256, ChangeKind changeKind, String reason, Instant createdAt, boolean current) {}
	public record Document(UUID id, UUID assetId, UUID applicationId, UUID interviewId, String fileName,
		AssetModels.Kind modality, long currentVersion, Revision revision, List<Fragment> items) {
		public Document { items = List.copyOf(items); }
	}
	public record State(Document document) {}
	public record Reference(UUID id, UUID documentId, UUID assetId, UUID applicationId, UUID interviewId,
		String fileName, AssetModels.Kind modality, long currentVersion, Revision revision, Fragment item) {}
}
