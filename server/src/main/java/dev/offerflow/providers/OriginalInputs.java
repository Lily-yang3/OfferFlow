package dev.offerflow.providers;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import dev.offerflow.assets.*;
import dev.offerflow.common.AppException;

@Component
public final class OriginalInputs {
	private final AssetService assets;
	private final ObjectProvider<OriginalStore> stores;
	public OriginalInputs(AssetService assets, ObjectProvider<OriginalStore> stores) {
		this.assets = assets; this.stores = stores;
	}

	public AssetSpool.File open(UUID owner, UUID asset, long version, AssetModels.Media media, long maximum, ProviderCall call) {
		call.check();
		if (media.bytes() < 1 || media.bytes() > maximum) throw new ProviderFailure(ProviderFailure.Problem.INPUT_TOO_LARGE);
		try {
			var row = assets.readableOriginal(owner, asset);
			binding(row, version, media);
			var store = stores.getIfAvailable();
			if (store == null) throw new ProviderFailure(ProviderFailure.Problem.DISABLED);
			var file = store.verified(row, Duration.ofMillis(call.remainingMillis()));
			try {
				binding(assets.readableOriginal(owner, asset), version, media);
				call.check();
				return file;
			} catch (RuntimeException rejected) {
				file.close();
				throw rejected;
			}
		} catch (IOException | SdkException unavailable) {
			throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE);
		} catch (AppException unavailable) {
			if (unavailable.status().value() != 404 && unavailable.status().value() != 409 && unavailable.status().value() != 429) throw unavailable;
			throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE);
		}
	}
	private static void binding(AssetModels.Row row, long version, AssetModels.Media media) {
		if (row.version() != version || row.expectedBytes() != media.bytes() || !row.sha256().equals(media.sha256())
				|| row.kind() != media.format().kind()) throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE);
	}
}
