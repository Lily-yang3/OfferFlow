package dev.offerflow.assets;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import static org.mockito.Mockito.*;

class AssetMaintenanceTest {
	@Test void legacyDeletionRecoveryIsNotStarvedByAnAbandonedUploadScanFailure() {
		var assets = mock(AssetService.class);
		var first = new AssetMapper.DeletedAsset(UUID.randomUUID(), UUID.randomUUID());
		var second = new AssetMapper.DeletedAsset(UUID.randomUUID(), UUID.randomUUID());
		when(assets.abandoned(25)).thenThrow(new DataAccessResourceFailureException("Synthetic first scan failure"));
		when(assets.legacyDeletions(25)).thenReturn(List.of(first, second));
		when(assets.resumeLegacyDeletion(second.ownerId(), second.id())).thenReturn(true);
		try (var maintenance = new AssetMaintenance(assets)) { maintenance.scan(); }
		verify(assets).resumeLegacyDeletion(first.ownerId(), first.id());
		verify(assets).resumeLegacyDeletion(second.ownerId(), second.id());
	}

	@Test void shutdownInterruptDoesNotStartAnotherLegacyCleanup() {
		var assets = mock(AssetService.class);
		var row = new AssetMapper.DeletedAsset(UUID.randomUUID(), UUID.randomUUID());
		when(assets.abandoned(25)).thenReturn(List.of());
		when(assets.legacyDeletions(25)).thenReturn(List.of(row));
		try (var maintenance = new AssetMaintenance(assets)) {
			Thread.currentThread().interrupt();
			try { maintenance.scan(); }
			finally { Thread.interrupted(); }
		}
		verify(assets, never()).resumeLegacyDeletion(any(), any());
	}

	@Test void oneInvalidLegacyCheckpointDoesNotPreventTheRestOfTheBatchFromResuming() {
		var assets = mock(AssetService.class);
		var first = new AssetMapper.DeletedAsset(UUID.randomUUID(), UUID.randomUUID());
		var second = new AssetMapper.DeletedAsset(UUID.randomUUID(), UUID.randomUUID());
		when(assets.abandoned(25)).thenReturn(List.of());
		when(assets.legacyDeletions(25)).thenReturn(List.of(first, second));
		when(assets.resumeLegacyDeletion(first.ownerId(), first.id())).thenThrow(new IllegalStateException("Synthetic invalid cleanup proof"));
		when(assets.resumeLegacyDeletion(second.ownerId(), second.id())).thenReturn(true);
		try (var maintenance = new AssetMaintenance(assets)) { maintenance.scan(); }
		verify(assets).resumeLegacyDeletion(second.ownerId(), second.id());
	}
}
