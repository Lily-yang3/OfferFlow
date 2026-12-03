package dev.offerflow.assets;

import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobModels.*;
import dev.offerflow.jobs.JobWorker;
import dev.offerflow.assets.AssetModels.*;

public final class AssetHandlers {
	private static final Logger log = LoggerFactory.getLogger(AssetHandlers.class);
	private final AssetService assets;
	private final OriginalStore store;
	private final MediaInspector inspector;
	private final JsonMapper json;
	public AssetHandlers(AssetService assets, OriginalStore store, MediaInspector inspector, JsonMapper json) {
		this.assets = assets; this.store = store; this.inspector = inspector; this.json = json;
	}

	public String verify(Lease lease) {
		var row = assets.sourceForLease(lease, Purpose.VERIFY).asset();
		try (var file = store.verified(row)) {
			return json.writeValueAsString(inspector.inspect(row, file));
		} catch (OriginalStore.ChangedOriginal changed) {
			return json.writeValueAsString(new Verification(row.id(), row.sha256(), false, Problem.FILE_CHANGED, null));
		} catch (IOException | SdkException unavailable) { throw retry(unavailable); }
	}

	public String cleanup(Lease lease) {
		var row = assets.sourceForLease(lease, Purpose.CLEANUP).asset();
		try { return json.writeValueAsString(store.erase(row)); }
		catch (SdkException unavailable) { throw retry(unavailable); }
	}

	public String purge(Lease lease) { return json.writeValueAsString(assets.purgeDerived(lease)); }

	private static JobWorker.WorkFailure retry(Exception failure) {
		log.atWarn().addKeyValue("event", "asset_dependency_failed").addKeyValue("error_type", failure.getClass().getSimpleName())
			.log("Asset execution failed; the durable job budget controls retries");
		return new JobWorker.WorkFailure(Failure.TRANSIENT_FAILURE);
	}
}
