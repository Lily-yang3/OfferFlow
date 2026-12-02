package dev.offerflow.assets;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import dev.offerflow.common.AppException;
import dev.offerflow.assets.AssetModels.*;
import static org.assertj.core.api.Assertions.*;

class UploadPolicyTest {
	private static final String HASH = "a".repeat(64);

	@ParameterizedTest
	@CsvSource({"AUDIO,recording.wav,200000000", "IMAGE,diagram.png,10000000", "PDF,notes.pdf,20000000"})
	void enforcesActualDecimalByteBoundaries(Kind kind, String name, long limit) {
		assertThatCode(() -> UploadPolicy.initialize(input(name, null, kind, limit))).doesNotThrowAnyException();
		assertThatThrownBy(() -> UploadPolicy.initialize(input(name, null, kind, limit + 1)))
			.isInstanceOf(AppException.class).extracting(error -> ((AppException) error).code()).isEqualTo("FILE_SIZE_LIMIT");
		assertThatThrownBy(() -> UploadPolicy.initialize(input(name, null, kind, 0))).isInstanceOf(AppException.class);
	}

	@Test
	void acceptsNamedSupportedFilesWithoutTreatingDeclaredMimeAsContentProof() {
		assertThatCode(() -> UploadPolicy.initialize(input("面试记录.WAV", "audio/x-wav", Kind.AUDIO, 100))).doesNotThrowAnyException();
		assertThatCode(() -> UploadPolicy.initialize(input("scan.jpeg", "application/octet-stream", Kind.IMAGE, 100))).doesNotThrowAnyException();
		assertThatCode(() -> UploadPolicy.initialize(input("notes.pdf", "", Kind.PDF, 100))).doesNotThrowAnyException();
		assertThatThrownBy(() -> UploadPolicy.initialize(input("notes.pdf", "image/png", Kind.PDF, 100))).isInstanceOf(AppException.class);
		assertThatThrownBy(() -> UploadPolicy.initialize(input("notes.pdf", null, Kind.AUDIO, 100))).isInstanceOf(AppException.class);
	}

	@Test
	void refusesPathsControlsUnsupportedAndMissingExtensions() {
		for (var name : new String[] {"../notes.pdf", "folder\\notes.pdf", "notes\n.pdf", "notes\u007f.pdf", "payload.svg", "pdf", "notes."}) {
			assertThatThrownBy(() -> UploadPolicy.initialize(input(name, null, Kind.PDF, 100)))
				.as("reject %s", name.replace("\n", "\\n")).isInstanceOf(AppException.class);
		}
	}

	@Test
	void rejectsDifferentBytesAndActualFormatEvenWhenDeclaredTypeWasPlausible() {
		var expected = new Digest(HASH, 100);
		assertThat(UploadPolicy.media(Kind.IMAGE, "photo.png", expected, new Media(Format.PNG, "b".repeat(64), 100, null, 2, 2, null)))
			.isEqualTo(Problem.FILE_CHANGED);
		assertThat(UploadPolicy.media(Kind.IMAGE, "photo.png", expected, new Media(Format.PNG, HASH, 101, null, 2, 2, null)))
			.isEqualTo(Problem.FILE_CHANGED);
		assertThat(UploadPolicy.media(Kind.IMAGE, "photo.png", expected, new Media(Format.JPEG, HASH, 100, null, 2, 2, null)))
			.isEqualTo(Problem.TYPE_MISMATCH);
		assertThat(UploadPolicy.media(Kind.AUDIO, "recording.wav", expected, new Media(Format.PDF, HASH, 100, null, null, null, 1)))
			.isEqualTo(Problem.TYPE_MISMATCH);
	}

	@Test
	void audioDurationLimitDoesNotRoundAnOverLimitResultDown() {
		var expected = new Digest(HASH, 100);
		assertThat(UploadPolicy.media(Kind.AUDIO, "recording.wav", expected, new Media(Format.WAV, HASH, 100, 3_600_000L, null, null, null))).isNull();
		assertThat(UploadPolicy.media(Kind.AUDIO, "recording.wav", expected, new Media(Format.WAV, HASH, 100, 3_600_001L, null, null, null)))
			.isEqualTo(Problem.LIMIT_EXCEEDED);
		assertThat(UploadPolicy.media(Kind.AUDIO, "recording.wav", expected, new Media(Format.WAV, HASH, 100, null, null, null, null)))
			.isEqualTo(Problem.CORRUPT_MEDIA);
	}

	@Test
	void imageChecksBothSidesAndDecodedPixelsWithoutIntegerOverflow() {
		var expected = new Digest(HASH, 100);
		assertThat(UploadPolicy.media(Kind.IMAGE, "image.png", expected, new Media(Format.PNG, HASH, 100, null, 10_000, 4_000, null))).isNull();
		for (var dimensions : new int[][] {{10_000, 4_001}, {10_001, 1}, {1, 10_001}, {Integer.MAX_VALUE, Integer.MAX_VALUE}}) {
			assertThat(UploadPolicy.media(Kind.IMAGE, "image.png", expected,
				new Media(Format.PNG, HASH, 100, null, dimensions[0], dimensions[1], null))).isEqualTo(Problem.LIMIT_EXCEEDED);
		}
		assertThat(UploadPolicy.media(Kind.IMAGE, "image.png", expected, new Media(Format.PNG, HASH, 100, null, 0, 1, null)))
			.isEqualTo(Problem.CORRUPT_MEDIA);
	}

	@Test
	void pdfPageBoundaryAndMissingOrContradictoryMetadataAreExplicit() {
		var expected = new Digest(HASH, 100);
		assertThat(UploadPolicy.media(Kind.PDF, "notes.pdf", expected, new Media(Format.PDF, HASH, 100, null, null, null, 100))).isNull();
		assertThat(UploadPolicy.media(Kind.PDF, "notes.pdf", expected, new Media(Format.PDF, HASH, 100, null, null, null, 101)))
			.isEqualTo(Problem.LIMIT_EXCEEDED);
		assertThat(UploadPolicy.media(Kind.PDF, "notes.pdf", expected, new Media(Format.PDF, HASH, 100, null, null, null, null)))
			.isEqualTo(Problem.CORRUPT_MEDIA);
		assertThat(UploadPolicy.media(Kind.PDF, "notes.pdf", expected, new Media(Format.PDF, HASH, 100, 1L, null, null, 1)))
			.isEqualTo(Problem.CORRUPT_MEDIA);
		assertThat(UploadPolicy.media(Kind.PDF, "notes.pdf", expected, null)).isEqualTo(Problem.CORRUPT_MEDIA);
	}

	private static Initialize input(String name, String contentType, Kind kind, long bytes) {
		return new Initialize(UUID.randomUUID(), UUID.randomUUID(), name, contentType, kind, bytes);
	}
}
