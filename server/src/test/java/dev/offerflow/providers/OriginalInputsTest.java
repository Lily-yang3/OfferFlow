package dev.offerflow.providers;

import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import dev.offerflow.assets.*;
import dev.offerflow.common.AppException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OriginalInputsTest {
	@TempDir Path temp;

	@Test void deletionBetweenTheTwoReadabilityChecksRejectsAndClosesTheAlreadyVerifiedSpool() throws Exception {
		var bytes = SyntheticAssets.image("png", 2, 2);
		var media = new AssetModels.Media(AssetModels.Format.PNG, SyntheticAssets.sha256(bytes), bytes.length, null, 2, 2, null);
		var row = row(media, 4);
		var assets = mock(AssetService.class);
		var store = mock(OriginalStore.class);
		@SuppressWarnings("unchecked") ObjectProvider<OriginalStore> stores = mock(ObjectProvider.class);
		when(stores.getIfAvailable()).thenReturn(store);
		when(assets.readableOriginal(row.ownerId(), row.id())).thenReturn(row).thenThrow(AppException.notFound());
		try (var spool = new AssetSpool(temp.toRealPath(), "worker")) {
			var file = spool.receive(new ByteArrayInputStream(bytes), bytes.length);
			when(store.verified(eq(row), any(Duration.class))).thenReturn(file);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
				new OriginalInputs(assets, stores).open(row.ownerId(), row.id(), 4, media, 10000, new ProviderCall(() -> {})))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.SOURCE_UNAVAILABLE));
			verify(assets, times(2)).readableOriginal(row.ownerId(), row.id());
			assertThat(Files.exists(file.path())).isFalse();
		}
	}

	@Test void changedVersionsOrSizesAreRejectedBeforeTouchingStorage() {
		var media = new AssetModels.Media(AssetModels.Format.PNG, "a".repeat(64), 100, null, 2, 2, null);
		var row = row(media, 5);
		var assets = mock(AssetService.class);
		@SuppressWarnings("unchecked") ObjectProvider<OriginalStore> stores = mock(ObjectProvider.class);
		when(assets.readableOriginal(row.ownerId(), row.id())).thenReturn(row);
		var inputs = new OriginalInputs(assets, stores);
		assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
			inputs.open(row.ownerId(), row.id(), 4, media, 100, new ProviderCall(() -> {})));
		assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
			inputs.open(row.ownerId(), row.id(), 5, media, 99, new ProviderCall(() -> {})));
		verifyNoInteractions(stores);
	}

	private static AssetModels.Row row(AssetModels.Media media, long version) {
		var owner = UUID.randomUUID(); var id = UUID.randomUUID(); var now = Instant.now();
		return new AssetModels.Row(id, owner, UUID.randomUUID(), UUID.randomUUID(), "synthetic.png", media.format().contentType(),
			media.format().kind(), media.bytes(), OriginalStore.objectKey(owner, id), AssetModels.UploadState.STORED, UUID.randomUUID(),
			media.sha256(), media.bytes(), null, UUID.randomUUID(), null, null, version, now, now, now.plusSeconds(60), null);
	}
}
