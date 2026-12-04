package dev.offerflow.recovery;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import dev.offerflow.assets.*;
import dev.offerflow.jobs.WorkerProcess;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(classes = WorkerProcess.Configuration.class, webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
	"spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jmx.enabled=false",
	"offerflow.assets.enabled=false", "offerflow.reminders.scheduling-enabled=false",
	"spring.datasource.hikari.maximum-pool-size=4", "spring.datasource.hikari.minimum-idle=1"
})
class RecoveryJournalIT {
	@Autowired RecoveryJournal journal;
	@Autowired AssetService assets;
	@Autowired AssetMapper assetMapper;
	@Autowired JdbcTemplate db;
	@Autowired DataSource dataSource;
	@Autowired PlatformTransactionManager transactions;

	@BeforeEach void isolatedManagedDatabase() {
		assertThat(journal.database()).matches("offerflow_recovery_core_[a-f0-9]{12}");
		assertThat(journal.journalSchema()).matches("of_journal_[a-f0-9]{16}");
		journal.assertReady();
	}

	record Fixture(UUID owner, AssetModels.View asset) {}
	private Fixture fixture() {
		var owner = UUID.randomUUID(); var application = UUID.randomUUID(); var interview = UUID.randomUUID();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic recovery fixture','UTC',UTC_TIMESTAMP(6))",
			owner.toString(), "recovery-" + owner.toString().replace("-", ""), "!not-an-authenticating-hash");
		db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic recovery','Fixture','INTERVIEWING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
			application.toString(), owner.toString());
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Synthetic round','COMPLETED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
			interview.toString(), owner.toString(), application.toString());
		return new Fixture(owner, assets.initialize(owner, UUID.randomUUID(),
			new AssetModels.Initialize(application, interview, "synthetic.pdf", "application/pdf", AssetModels.Kind.PDF, 100)));
	}
	private Map<String, Object> mutations(UUID owner) {
		var result = new java.util.LinkedHashMap<String, Object>();
		for (var table : List.of("processing_jobs", "job_input_snapshots", "outbox_events", "asset_runs", "idempotency_records")) {
			result.put(table, db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id=?", Long.class, owner.toString()));
		}
		result.put("binding", journal.binding());
		result.put("journal", journal.state());
		return Map.copyOf(result);
	}

	@ParameterizedTest @ValueSource(longs = {1, 7})
	void restoredGenerationsRequireReconciliationAndUntrustedBindingsNeverReturnAvailable(long generation) {
		assertThat(journal.usageReconciliationRequired()).isFalse();
		new TransactionTemplate(transactions).executeWithoutResult(status -> {
			db.update("UPDATE " + journal.qualified() + ".recovery_instances SET generation=? WHERE database_name=?", generation, journal.database());
			assertThatThrownBy(journal::usageReconciliationRequired).isInstanceOf(RecoveryJournal.Blocked.class);
			db.update("UPDATE recovery_binding SET generation=? WHERE singleton_id=1", generation);
			journal.assertReady();
			assertThat(journal.usageReconciliationRequired()).isTrue();
			try (var context = new GenericApplicationContext()) {
				var reloaded = new RecoveryJournal(dataSource, journal.journalSchema(), false, context);
				assertThat(reloaded.usageReconciliationRequired()).isTrue();
				assertThatThrownBy(() -> new RecoveryJournal(dataSource, "", false, context)).isInstanceOf(RecoveryJournal.Blocked.class);
			}
			status.setRollbackOnly();
		});
		assertThat(journal.usageReconciliationRequired()).isFalse();
	}

	@Test
	void aTombstoneAndItsIndependentJournalCommitOrRollBackTogether() {
		var fixture = fixture();
		var before = mutations(fixture.owner());
		var key = UUID.randomUUID();
		var input = new AssetModels.VersionInput(fixture.asset().version());
		assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> {
			assets.delete(fixture.owner(), fixture.asset().id(), key, input);
			throw new IllegalStateException("synthetic rollback after journal append");
		})).hasMessage("synthetic rollback after journal append");
		assertThat(mutations(fixture.owner())).isEqualTo(before);
		assertThat(assets.get(fixture.owner(), fixture.asset().id())).isEqualTo(fixture.asset());
		var deleted = assets.delete(fixture.owner(), fixture.asset().id(), key, input);
		var committed = mutations(fixture.owner());
		assertThat(assets.delete(fixture.owner(), fixture.asset().id(), key, input)).isEqualTo(deleted);
		assertThat(mutations(fixture.owner())).isEqualTo(committed);
		var records = journal.deletions(((RecoveryJournal.State) before.get("journal")).sequence(), 100);
		assertThat(records).hasSize(1);
		assertThat(records.getFirst().ownerId()).isEqualTo(fixture.owner());
		assertThat(records.getFirst().assetId()).isEqualTo(fixture.asset().id());
		assertThat(records.getFirst().requestedAt()).isEqualTo(deleted.deleteRequestedAt());
		assertThat(journal.binding().sequence()).isEqualTo(journal.state().sequence());
	}

	@Test
	void concurrentOwnersAppendContiguousFactsWithoutLosingEitherTombstone() throws Exception {
		var one = fixture(); var two = fixture();
		var before = journal.state().sequence();
		var barrier = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var first = pool.submit(() -> { barrier.await(); return assets.delete(one.owner(), one.asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(one.asset().version())); });
			var second = pool.submit(() -> { barrier.await(); return assets.delete(two.owner(), two.asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(two.asset().version())); });
			barrier.countDown();
			assertThat(first.get(20, TimeUnit.SECONDS).deleteRequestedAt()).isNotNull();
			assertThat(second.get(20, TimeUnit.SECONDS).deleteRequestedAt()).isNotNull();
		}
		var records = journal.deletions(before, 100);
		assertThat(records).extracting(RecoveryJournal.Deletion::sequence).containsExactly(before + 1, before + 2);
		assertThat(records).extracting(RecoveryJournal.Deletion::assetId).containsExactlyInAnyOrder(one.asset().id(), two.asset().id());
		assertThat(journal.binding().sequence()).isEqualTo(before + 2);
		assertThat(journal.state().sequence()).isEqualTo(before + 2);
	}

	@Test
	void aPreexistingSnapshotStillSeesTheCommittedBindingAndTheImmutableDeletion() throws Exception {
		var fixture = fixture();
		var before = journal.state().sequence();
		var snapshot = new CountDownLatch(1);
		var committedRow = new CompletableFuture<AssetModels.Row>();
		try (var pool = Executors.newSingleThreadExecutor()) {
			var reader = pool.submit(() -> {
				var transaction = new TransactionTemplate(transactions);
				transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
				transaction.executeWithoutResult(status -> {
					assertThat(journal.binding().sequence()).isEqualTo(before);
					snapshot.countDown();
					try { journal.record(committedRow.get(10, TimeUnit.SECONDS)); }
					catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
					catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failed) { throw new IllegalStateException(failed); }
				});
			});
			try {
				assertThat(snapshot.await(10, TimeUnit.SECONDS)).isTrue();
				var deleted = assets.delete(fixture.owner(), fixture.asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(fixture.asset().version()));
				var committed = mutations(fixture.owner());
				committedRow.complete(assetMapper.row(fixture.owner(), fixture.asset().id()));
				reader.get(20, TimeUnit.SECONDS);
				assertThat(mutations(fixture.owner())).isEqualTo(committed);
				assertThat(assets.get(fixture.owner(), fixture.asset().id())).isEqualTo(deleted);
				assertThat(journal.deletions(before, 100)).extracting(RecoveryJournal.Deletion::assetId).containsExactly(fixture.asset().id());
				assertThat(journal.state().sequence()).isEqualTo(before + 1);
			} finally {
				committedRow.completeExceptionally(new IllegalStateException("Synthetic snapshot fixture is closing"));
			}
		}
	}

	@Test
	void quarantineRejectsTheWholeDeletionTransactionAndMissingConfigurationDoesNotBecomeUnmanaged() {
		var fixture = fixture();
		var before = mutations(fixture.owner());
		assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> {
			db.update("UPDATE " + journal.qualified() + ".recovery_instances SET state='BACKUP',operation_id=? WHERE database_name=?",
				UUID.randomUUID().toString(), journal.database());
			assets.delete(fixture.owner(), fixture.asset().id(), UUID.randomUUID(), new AssetModels.VersionInput(fixture.asset().version()));
			return null;
		})).isInstanceOf(RecoveryJournal.Blocked.class);
		assertThat(mutations(fixture.owner())).isEqualTo(before);
		assertThat(assets.get(fixture.owner(), fixture.asset().id())).isEqualTo(fixture.asset());
		try (var context = new GenericApplicationContext()) {
			assertThatThrownBy(() -> new RecoveryJournal(dataSource, "", false, context)).isInstanceOf(RecoveryJournal.Blocked.class);
		}
		new TransactionTemplate(transactions).executeWithoutResult(status -> {
			db.update("UPDATE recovery_binding SET generation=generation+1 WHERE singleton_id=1");
			assertThatThrownBy(journal::assertReady).isInstanceOf(RecoveryJournal.Blocked.class);
			status.setRollbackOnly();
		});
		journal.assertReady();
	}
}
