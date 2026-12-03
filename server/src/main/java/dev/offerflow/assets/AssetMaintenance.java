package dev.offerflow.assets;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AssetMaintenance implements AutoCloseable {
	private static final Logger log = LoggerFactory.getLogger(AssetMaintenance.class);
	private final java.util.concurrent.ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
		Thread.ofPlatform().daemon().name("offerflow-abandoned-uploads").factory());
	private final AssetService assets;
	public AssetMaintenance(AssetService assets) { this.assets = assets; }
	public void start() { executor.scheduleWithFixedDelay(this::scan, 0, 60, TimeUnit.SECONDS); }
	public void scan() {
		try {
			for (var row : assets.abandoned(25)) {
				if (Thread.currentThread().isInterrupted()) return;
				if (assets.expire(row.ownerId(), row.id())) {
					log.atInfo().addKeyValue("event", "asset_upload_expired").addKeyValue("asset_id", row.id())
						.log("Expired upload queued for fenced original cleanup");
				}
			}
		} catch (RuntimeException failure) {
			log.atError().addKeyValue("event", "asset_abandonment_scan_failed")
				.addKeyValue("error_type", failure.getClass().getSimpleName())
				.log("Abandoned uploads remain pending; the next bounded scan will retry");
		}
		try {
			for (var row : assets.legacyDeletions(25)) {
				if (Thread.currentThread().isInterrupted()) return;
				try {
					if (assets.resumeLegacyDeletion(row.ownerId(), row.id())) {
						log.atInfo().addKeyValue("event", "asset_legacy_cleanup_resumed").addKeyValue("asset_id", row.id())
							.log("Original-only deletion queued for derived content cleanup");
					}
				} catch (RuntimeException failure) {
					log.atError().addKeyValue("event", "asset_legacy_cleanup_resume_failed").addKeyValue("asset_id", row.id())
						.addKeyValue("error_type", failure.getClass().getSimpleName())
						.log("Legacy cleanup could not resume; remaining records will still be checked");
				}
			}
		} catch (RuntimeException failure) {
			log.atError().addKeyValue("event", "asset_legacy_cleanup_scan_failed")
				.addKeyValue("error_type", failure.getClass().getSimpleName())
				.log("Legacy deletions remain pending; the next bounded scan will retry");
		}
	}
	@Override public void close() { executor.shutdownNow(); }
}
