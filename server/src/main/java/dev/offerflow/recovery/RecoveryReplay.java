package dev.offerflow.recovery;

import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.AssetHandlers;
import dev.offerflow.assets.AssetModels;
import dev.offerflow.assets.AssetService;
import dev.offerflow.assets.OriginalStore;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.jobs.JobModels;
import dev.offerflow.jobs.JobService;
import dev.offerflow.jobs.JobWorker;

@Service
@ConditionalOnProperty(name = {"offerflow.recovery.command", "offerflow.assets.enabled"}, havingValue = "true")
public class RecoveryReplay {
	public record Result(UUID operation, long records, long restoredAssets, long absentFromBackup, long generation) {}
	private final RecoveryJournal journal;
	private final RecoveryAdmin admin;
	private final AssetService assets;
	private final OriginalStore originals;
	private final JobService jobs;
	private final JobMapper mapper;
	private final JobWorker worker;

	public RecoveryReplay(RecoveryJournal journal, RecoveryAdmin admin, AssetService assets, OriginalStore originals,
			JobService jobs, JobMapper mapper, AssetHandlers handlers, JsonMapper json) {
		this.journal = journal; this.admin = admin; this.assets = assets; this.originals = originals;
		this.jobs = jobs; this.mapper = mapper;
		this.worker = new JobWorker(jobs, Map.of("asset.cleanup", handlers::cleanup, AssetService.PURGE_STEP, handlers::purge),
			UUID.randomUUID(), json);
	}

	public Result run(UUID operation, boolean retryFailed) {
		admin.requireQuiescent();
		var before = journal.state();
		RecoveryAdmin.requireOperation(before, "RESTORING", operation);
		if (before.restoredObjectsSha256() == null) throw new RecoveryJournal.Blocked();
		originals.checkBucket(false);
		long sequence = 0, present = 0, absent = 0;
		while (true) {
			var page = journal.deletions(sequence, 100);
			if (page.isEmpty()) break;
			for (var deletion : page) {
				if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Recovery was interrupted; the gate remains closed.");
				if (deletion.sequence() != Math.addExact(sequence, 1)) throw new RecoveryJournal.Blocked();
				var prepared = assets.replayDeletion(operation, deletion.ownerId(), deletion.assetId());
				if (prepared.isEmpty()) {
					originals.eraseRecorded(deletion.ownerId(), deletion.assetId());
					absent++;
				} else {
					var asset = prepared.orElseThrow();
					if (asset.canRetry() && retryFailed) {
						asset = assets.retry(deletion.ownerId(), deletion.assetId(), UUID.randomUUID(), new AssetModels.VersionInput(asset.version()));
					}
					completeCleanup(deletion.ownerId(), asset);
					originals.eraseRecorded(deletion.ownerId(), deletion.assetId());
					var verified = assets.get(deletion.ownerId(), deletion.assetId());
					if (verified.state() != AssetModels.State.DELETED || verified.canDownload()
							|| verified.deletion() == null || !verified.deletion().originalErased()
							|| !verified.deletion().derivedPurged()) throw new RecoveryJournal.Blocked();
					present++;
				}
				sequence = deletion.sequence();
			}
		}
		if (sequence != before.sequence()) throw new RecoveryJournal.Blocked();
		var complete = admin.finishRestore(operation, sequence);
		return new Result(operation, sequence, present, absent, complete.generation());
	}

	private void completeCleanup(UUID owner, AssetModels.View asset) {
		var jobId = asset.cleanup().id();
		for (var stepNumber = 0; stepNumber < 2; stepNumber++) {
			var job = jobs.get(owner, jobId);
			if (job.state() == JobModels.JobState.COMPLETED) return;
			if (job.state() == JobModels.JobState.RUNNING) {
				jobs.recover(job.id());
				job = jobs.get(owner, jobId);
			}
			var current = job;
			var events = job.dispatches().stream().filter(event -> current.steps().stream().anyMatch(step ->
				step.id().equals(event.stepId()) && event.attempt() == step.attempt() + 1
					&& (step.state() == JobModels.StepState.QUEUED || step.state() == JobModels.StepState.RETRY_WAIT))).toList();
			if (events.size() != 1) throw new IllegalStateException("Cleanup cannot advance yet; the recovery gate remains closed.");
			var receipt = worker.process(mapper.envelope(events.getFirst().id()));
			if (receipt.claim() != JobModels.ClaimStatus.ACQUIRED || receipt.persistence() != JobModels.FinishStatus.COMMITTED
					|| receipt.failure() != null) {
				throw new IllegalStateException("Cleanup did not commit; retry explicitly after the recorded job delay or failure is resolved.");
			}
		}
		if (jobs.get(owner, jobId).state() != JobModels.JobState.COMPLETED) throw new RecoveryJournal.Blocked();
	}
}
