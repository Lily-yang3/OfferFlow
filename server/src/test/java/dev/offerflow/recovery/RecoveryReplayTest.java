package dev.offerflow.recovery;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.*;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.jobs.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RecoveryReplayTest {
	private final RecoveryJournal journal = mock(RecoveryJournal.class);
	private final RecoveryAdmin admin = mock(RecoveryAdmin.class);
	private final AssetService assets = mock(AssetService.class);
	private final OriginalStore originals = mock(OriginalStore.class);
	private final JobService jobs = mock(JobService.class);
	private final JobMapper mapper = mock(JobMapper.class);
	private final AssetHandlers handlers = mock(AssetHandlers.class);
	private final RecoveryReplay replay = new RecoveryReplay(journal, admin, assets, originals, jobs, mapper, handlers, JsonMapper.builder().build());
	private final UUID operation = UUID.randomUUID(), instance = UUID.randomUUID(), backup = UUID.randomUUID();

	private RecoveryJournal.State state(long sequence, String objects) {
		return new RecoveryJournal.State(instance, "synthetic_recovery", "RESTORING", sequence, 1, operation, backup, "a".repeat(64), objects);
	}
	private RecoveryJournal.Deletion deletion(long sequence) {
		return new RecoveryJournal.Deletion(UUID.randomUUID(), UUID.randomUUID(), sequence, Instant.EPOCH);
	}
	private void page(RecoveryJournal.Deletion deletion) {
		when(journal.state()).thenReturn(state(1, "b".repeat(64)));
		when(journal.deletions(0, 100)).thenReturn(List.of(deletion));
		when(journal.deletions(1, 100)).thenReturn(List.of());
		when(admin.finishRestore(operation, 1)).thenReturn(state(1, "b".repeat(64)));
	}

	@Test
	void theSameRecoveryCommandReusesItsRecordedCleanupAcrossMapIterationOrders() {
		var owner = UUID.randomUUID();
		var asset = UUID.randomUUID();
		var assetMapper = mock(AssetMapper.class);
		var idempotency = mock(IdempotencyMapper.class);
		var cleanup = mock(dev.offerflow.agents.AgentCleanup.class);
		var view = mock(AssetModels.View.class);
		var saved = new AtomicReference<IdempotencyMapper.Replay>();
		var key = UUID.nameUUIDFromBytes((operation + ":" + asset).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
		when(journal.authorizeReplay(operation, owner, asset)).thenReturn(
			new RecoveryJournal.Deletion(asset, owner, 1, Instant.EPOCH));
		when(assetMapper.owner(asset)).thenReturn(owner);
		when(mapper.now()).thenReturn(Instant.EPOCH);
		doAnswer(call -> {
			saved.compareAndSet(null, new IdempotencyMapper.Replay(call.getArgument(3), asset));
			return null;
		}).when(idempotency).reserve(eq(owner), eq("RESTORE_ASSET_DELETE"), eq(key), anyString(), any(), eq(Instant.EPOCH));
		when(idempotency.replay(owner, "RESTORE_ASSET_DELETE", key)).thenAnswer(call -> saved.get());
		var actualJson = JsonMapper.builder().build();
		for (var order : List.of(Comparator.<String>naturalOrder(), Comparator.<String>reverseOrder())) {
			var requestJson = mock(JsonMapper.class);
			when(requestJson.writeValueAsBytes(any())).thenAnswer(call -> {
				Object input = call.getArgument(0);
				if (input instanceof Map<?, ?> content) {
					var ordered = new TreeMap<String, Object>(order);
					content.forEach((name, value) -> ordered.put(name.toString(), value));
					input = ordered;
				}
				return actualJson.writeValueAsBytes(input);
			});
			var service = spy(new AssetService(assetMapper, mapper, jobs, cleanup, idempotency, requestJson, journal));
			doReturn(view).when(service).get(owner, asset);
			assertThat(service.replayDeletion(operation, owner, asset)).containsSame(view);
		}
		verify(idempotency, times(2)).replay(owner, "RESTORE_ASSET_DELETE", key);
		verifyNoInteractions(jobs, cleanup);
	}

	@Test
	void deletedAssetsAbsentFromAnOldBackupStillGetPermanentOriginalBarriers() {
		var first = deletion(1);
		var second = deletion(2);
		when(journal.state()).thenReturn(state(2, "b".repeat(64)));
		when(journal.deletions(0, 100)).thenReturn(List.of(first, second));
		when(journal.deletions(2, 100)).thenReturn(List.of());
		when(assets.replayDeletion(any(), any(), any())).thenReturn(Optional.empty());
		when(admin.finishRestore(operation, 2)).thenReturn(state(2, "b".repeat(64)));
		assertThat(replay.run(operation, false)).isEqualTo(new RecoveryReplay.Result(operation, 2, 0, 2, 1));
		var order = inOrder(assets, originals, admin);
		order.verify(admin).requireQuiescent();
		order.verify(originals).checkBucket(false);
		order.verify(assets).replayDeletion(operation, first.ownerId(), first.assetId());
		order.verify(originals).eraseRecorded(first.ownerId(), first.assetId());
		order.verify(assets).replayDeletion(operation, second.ownerId(), second.assetId());
		order.verify(originals).eraseRecorded(second.ownerId(), second.assetId());
		order.verify(admin).finishRestore(operation, 2);
		verifyNoInteractions(jobs);
	}

	@Test
	void aMissingJournalSequenceCannotBeHiddenByTheFinalHighWaterMark() {
		var missingFirst = deletion(2);
		when(journal.state()).thenReturn(state(2, "b".repeat(64)));
		when(journal.deletions(0, 100)).thenReturn(List.of(missingFirst));
		assertThatThrownBy(() -> replay.run(operation, false)).isInstanceOf(RecoveryJournal.Blocked.class);
		verifyNoInteractions(assets);
		verify(admin, never()).finishRestore(any(), anyLong());
	}

	@Test
	void anUnverifiedObjectPhaseOrDifferentOperationCannotOpenTheGate() {
		when(journal.state()).thenReturn(state(0, null));
		assertThatThrownBy(() -> replay.run(operation, false)).isInstanceOf(RecoveryJournal.Blocked.class);
		when(journal.state()).thenReturn(state(0, "b".repeat(64)));
		assertThatThrownBy(() -> replay.run(UUID.randomUUID(), false)).isInstanceOf(RecoveryJournal.Blocked.class);
		verifyNoInteractions(originals, assets, jobs);
		verify(admin, never()).finishRestore(any(), anyLong());
	}

	@Test
	void storageFailureLeavesTheGateClosedWithoutAdvancingToLaterRecords() {
		var deletion = deletion(1);
		page(deletion);
		when(assets.replayDeletion(operation, deletion.ownerId(), deletion.assetId())).thenReturn(Optional.empty());
		doThrow(new IllegalStateException("synthetic store unavailable")).when(originals).eraseRecorded(deletion.ownerId(), deletion.assetId());
		assertThatThrownBy(() -> replay.run(operation, false)).hasMessage("synthetic store unavailable");
		verify(admin, never()).finishRestore(any(), anyLong());
		verify(journal, never()).deletions(1, 100);
	}

	@Test
	void exhaustedCleanupRequiresExplicitAuthorizationRatherThanAnAutomaticNewBudget() {
		var deletion = deletion(1);
		page(deletion);
		var failed = mock(AssetModels.View.class);
		var pending = mock(JobModels.JobView.class);
		when(pending.id()).thenReturn(UUID.randomUUID());
		when(pending.state()).thenReturn(JobModels.JobState.FAILED);
		when(pending.dispatches()).thenReturn(List.of());
		when(failed.cleanup()).thenReturn(pending);
		when(failed.canRetry()).thenReturn(true);
		when(failed.version()).thenReturn(4L);
		when(assets.replayDeletion(operation, deletion.ownerId(), deletion.assetId())).thenReturn(Optional.of(failed));
		when(jobs.get(deletion.ownerId(), pending.id())).thenReturn(pending);
		assertThatThrownBy(() -> replay.run(operation, false)).hasMessageContaining("cannot advance");
		verify(assets, never()).retry(any(), any(), any(), any());
		verify(admin, never()).finishRestore(any(), anyLong());

		var complete = mock(AssetModels.View.class);
		var committed = mock(JobModels.JobView.class);
		when(committed.id()).thenReturn(UUID.randomUUID());
		when(committed.state()).thenReturn(JobModels.JobState.COMPLETED);
		when(complete.cleanup()).thenReturn(committed);
		when(complete.state()).thenReturn(AssetModels.State.DELETED);
		when(complete.deletion()).thenReturn(new AssetModels.DeletionProgress(true, true, Instant.EPOCH));
		when(jobs.get(deletion.ownerId(), committed.id())).thenReturn(committed);
		when(assets.retry(eq(deletion.ownerId()), eq(deletion.assetId()), any(), eq(new AssetModels.VersionInput(4L)))).thenReturn(complete);
		when(assets.get(deletion.ownerId(), deletion.assetId())).thenReturn(complete);
		assertThat(replay.run(operation, true).restoredAssets()).isEqualTo(1);
		verify(assets).retry(eq(deletion.ownerId()), eq(deletion.assetId()), any(), eq(new AssetModels.VersionInput(4L)));
		verify(admin).finishRestore(operation, 1);
	}

	@Test
	void aStaleCleanupCommitIsNotADeletionProof() {
		var deletion = deletion(1);
		page(deletion);
		var asset = mock(AssetModels.View.class);
		var job = mock(JobModels.JobView.class);
		var jobId = UUID.randomUUID();
		var step = new JobModels.StepView(UUID.randomUUID(), "asset.cleanup", JobModels.StepState.QUEUED, 0, 3, null, null, Instant.EPOCH);
		var event = new JobModels.Envelope(UUID.randomUUID(), jobId, step.id(), UUID.randomUUID(), 1, 1, UUID.randomUUID());
		when(job.id()).thenReturn(jobId);
		when(job.state()).thenReturn(JobModels.JobState.QUEUED);
		when(job.steps()).thenReturn(List.of(step));
		when(job.dispatches()).thenReturn(List.of(new JobModels.DispatchView(event.eventId(), step.id(), 1,
			JobModels.PublishState.PENDING, 0, 8, null, Instant.EPOCH)));
		when(asset.cleanup()).thenReturn(job);
		when(assets.replayDeletion(operation, deletion.ownerId(), deletion.assetId())).thenReturn(Optional.of(asset));
		when(jobs.get(deletion.ownerId(), jobId)).thenReturn(job);
		when(mapper.envelope(event.eventId())).thenReturn(event);
		when(jobs.claim(eq(event), any())).thenAnswer(call -> new JobModels.Claim(JobModels.ClaimStatus.ACQUIRED,
			new JobModels.Lease(event, call.getArgument(1), 1, "asset.cleanup", "{}", List.of())));
		when(handlers.cleanup(any())).thenReturn("{}");
		when(jobs.complete(any(), eq("{}"))).thenReturn(JobModels.FinishStatus.STALE);
		assertThatThrownBy(() -> replay.run(operation, false)).hasMessageContaining("did not commit");
		verify(admin, never()).finishRestore(any(), anyLong());
		verify(originals, never()).eraseRecorded(any(), any());
	}
}
