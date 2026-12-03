package dev.offerflow.assets;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.exception.SdkClientException;
import dev.offerflow.common.AppException;
import dev.offerflow.assets.AssetModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AssetTransfersTest {
	@TempDir Path temp;
	@BeforeEach void canonicalTemporaryDirectory() throws java.io.IOException { temp = temp.toRealPath(); }
	private final AssetService assets = mock(AssetService.class);
	private final OriginalStore store = mock(OriginalStore.class);
	private final UUID owner = UUID.randomUUID();
	private final UUID id = UUID.randomUUID();
	private final UUID token = UUID.randomUUID();

	private Row row() {
		return new Row(id, owner, UUID.randomUUID(), UUID.randomUUID(), "synthetic.pdf", "application/pdf", Kind.PDF,
			3, "synthetic/test", UploadState.RECEIVING, token, "a".repeat(64), 3L, null, null, null, null,
			1, Instant.now(), Instant.now(), Instant.now().plusSeconds(3600), null);
	}

	@Test void doesNotSendAnIncompleteBodyToStorage() throws Exception {
		when(assets.beginUpload(owner, id, 0)).thenReturn(row());
		try (var spool = new AssetSpool(temp, "web")) {
			var transfer = new AssetTransfers(assets, spool, store);
			assertThatThrownBy(() -> transfer.upload(owner, id, 0, new ByteArrayInputStream(new byte[2])))
				.isInstanceOfSatisfying(AppException.class, failure -> assertThat(failure.code()).isEqualTo("UPLOAD_LENGTH_MISMATCH"));
			verify(assets).recordUploadFailure(owner, id, token, UploadFailure.LENGTH_MISMATCH);
			verifyNoInteractions(store);
		}
	}

	@Test void recordsUnknownStorageOutcomeWithoutRetryingTheConditionalWrite() throws Exception {
		when(assets.beginUpload(owner, id, 0)).thenReturn(row());
		when(assets.stageUpload(eq(owner), eq(id), eq(token), any())).thenReturn(row());
		doThrow(SdkClientException.create("synthetic transport loss")).when(store).create(any(), any());
		try (var spool = new AssetSpool(temp, "web")) {
			assertThatThrownBy(() -> new AssetTransfers(assets, spool, store).upload(owner, id, 0, new ByteArrayInputStream(new byte[3])))
				.isInstanceOfSatisfying(AppException.class, failure -> assertThat(failure.code()).isEqualTo("ASSET_STORAGE_UNAVAILABLE"));
			verify(store, times(1)).create(any(), any());
			verify(assets).recordUploadFailure(owner, id, token, UploadFailure.REMOTE_UNKNOWN);
			verify(assets, never()).recordStored(any(), any(), any(), any());
		}
	}

	@Test void aDeletionDuringDownloadPreventsThePreparedBytesFromBeingReleased() throws Exception {
		var row = row();
		when(assets.readableOriginal(owner, id)).thenReturn(row).thenThrow(AppException.conflict());
		try (var spool = new AssetSpool(temp, "web")) {
			var file = spool.receive(new ByteArrayInputStream(new byte[3]), 3);
			when(store.verified(row)).thenReturn(file);
			assertThatThrownBy(() -> new AssetTransfers(assets, spool, store).download(owner, id)).isInstanceOf(AppException.class);
			assertThat(file.path()).doesNotExist();
			verify(assets, times(2)).readableOriginal(owner, id);
		}
	}
}
