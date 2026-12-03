package dev.offerflow.recovery;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import dev.offerflow.recovery.RecoveryJournal.Blocked;
import dev.offerflow.recovery.RecoveryJournal.State;

@Service
@ConditionalOnProperty(name = "offerflow.recovery.command", havingValue = "true")
public class RecoveryAdmin {
	public record Backup(UUID instanceId, UUID backupId, long sequence, long generation,
		String databaseSha256, String objectsSha256) {}
	private final RecoveryJournal journal;
	private final JdbcTemplate jdbc;

	public RecoveryAdmin(RecoveryJournal journal, DataSource dataSource) {
		this.journal = journal; this.jdbc = new JdbcTemplate(dataSource);
	}

	public void requireQuiescent() {
		var visibility = jdbc.queryForObject("""
			SELECT COUNT(*) FROM information_schema.user_privileges
			WHERE privilege_type='PROCESS'
				AND grantee=CONCAT(QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',1)),'@',QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',-1)))
			""", Integer.class);
		if (visibility == null || visibility != 1) {
			throw new IllegalStateException("Recovery requires a dedicated management account with a direct global PROCESS grant; partial connection visibility is not sufficient.");
		}
		var others = jdbc.queryForObject("""
			SELECT COUNT(*) FROM information_schema.processlist WHERE db=DATABASE() AND id<>CONNECTION_ID()
			""", Long.class);
		if (others == null || others != 0) {
			throw new IllegalStateException("Stop this database's API, worker and other clients before a recovery command.");
		}
	}

	@Transactional
	public State initialize() {
		requireQuiescent();
		var table = journal.qualified();
		var binding = jdbc.queryForMap("SELECT * FROM recovery_binding WHERE singleton_id=1 FOR UPDATE");
		if (binding.get("instance_id") != null) {
			journal.assertReady();
			return journal.state();
		}
		if (jdbc.queryForObject("SELECT COUNT(*) FROM " + table + ".recovery_instances WHERE database_name=?",
				Integer.class, journal.database()) != 0) throw new Blocked();
		var instance = UUID.randomUUID().toString();
		jdbc.update("INSERT INTO " + table + ".recovery_instances"
			+ " (instance_id,database_name,state,updated_at) VALUES (?,?,'READY',UTC_TIMESTAMP(6))", instance, journal.database());
		jdbc.update("""
			INSERT INTO %s.recovery_deletions (instance_id,asset_id,owner_id,sequence_no,requested_at)
			SELECT ?,id,owner_id,ROW_NUMBER() OVER (ORDER BY delete_requested_at,id),delete_requested_at
			FROM assets WHERE delete_requested_at IS NOT NULL
			""".formatted(table), instance);
		var sequence = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + ".recovery_deletions WHERE instance_id=?", Long.class, instance);
		changed(jdbc.update("UPDATE " + table + ".recovery_instances SET sequence_no=? WHERE instance_id=?", sequence, instance));
		changed(jdbc.update("""
			UPDATE recovery_binding SET instance_id=?,journal_schema=?,applied_sequence=?
			WHERE singleton_id=1 AND instance_id IS NULL
			""", instance, journal.journalSchema(), sequence));
		return journal.state();
	}

	@Transactional
	public State beginBackup(UUID operation) {
		var state = journal.state(true);
		journal.assertReady();
		requireQuiescent();
		requireSettled();
		changed(jdbc.update("UPDATE " + journal.qualified() + ".recovery_instances"
			+ " SET state='BACKUP',operation_id=?,updated_at=UTC_TIMESTAMP(6) WHERE instance_id=? AND state='READY'",
			operation.toString(), state.instanceId().toString()));
		return journal.state();
	}

	public void requireSettled() {
		var jobs = jdbc.queryForObject("SELECT COUNT(*) FROM processing_jobs WHERE state IN ('QUEUED','RUNNING','RETRY_WAIT')", Long.class);
		var assets = jdbc.queryForObject("""
			SELECT COUNT(*) FROM assets WHERE (delete_requested_at IS NULL AND upload_state<>'STORED')
				OR (delete_requested_at IS NOT NULL AND derived_purged_at IS NULL)
			""", Long.class);
		if (jobs == null || jobs != 0 || assets == null || assets != 0) {
			throw new IllegalStateException("Finish or explicitly cancel pending jobs, uploads and deletion cleanup before an offline backup.");
		}
	}

	@Transactional
	public Backup finishBackup(UUID operation, String databaseHash, String objectsHash) {
		hash(databaseHash); hash(objectsHash);
		var state = journal.state(true);
		requireOperation(state, "BACKUP", operation);
		requireQuiescent();
		var binding = journal.binding();
		if (binding.sequence() != state.sequence() || binding.generation() != state.generation()
				|| !state.instanceId().equals(binding.instanceId())) throw new Blocked();
		jdbc.update("""
			INSERT INTO %s.recovery_backups
				(instance_id,backup_id,sequence_no,generation,database_sha256,objects_sha256,created_at)
			VALUES (?,?,?,?,?,?,UTC_TIMESTAMP(6))
			""".formatted(journal.qualified()), state.instanceId().toString(), operation.toString(),
			state.sequence(), state.generation(), databaseHash, objectsHash);
		changed(jdbc.update("UPDATE " + journal.qualified() + ".recovery_instances"
			+ " SET state='READY',operation_id=NULL,updated_at=UTC_TIMESTAMP(6) WHERE instance_id=? AND state='BACKUP' AND operation_id=?",
			state.instanceId().toString(), operation.toString()));
		return backup(operation);
	}

	@Transactional
	public State abortBackup(UUID operation) {
		var state = journal.state(true);
		requireOperation(state, "BACKUP", operation);
		requireQuiescent();
		var binding = journal.binding();
		if (!state.instanceId().equals(binding.instanceId()) || binding.sequence() != state.sequence()
				|| binding.generation() != state.generation()) throw new Blocked();
		changed(jdbc.update("UPDATE " + journal.qualified() + ".recovery_instances"
			+ " SET state='READY',operation_id=NULL,updated_at=UTC_TIMESTAMP(6)"
			+ " WHERE instance_id=? AND state='BACKUP' AND operation_id=?", state.instanceId().toString(), operation.toString()));
		return journal.state();
	}

	public Backup backup(UUID id) {
		var state = journal.state();
		var rows = jdbc.query("""
			SELECT instance_id,backup_id,sequence_no,generation,database_sha256,objects_sha256
			FROM %s.recovery_backups WHERE instance_id=? AND backup_id=?
			""".formatted(journal.qualified()), (row, index) -> new Backup(UUID.fromString(row.getString(1)),
				UUID.fromString(row.getString(2)), row.getLong(3), row.getLong(4), row.getString(5), row.getString(6)),
			state.instanceId().toString(), id.toString());
		if (rows.size() != 1) throw new Blocked();
		return rows.getFirst();
	}

	@Transactional
	public State beginRestore(UUID operation, UUID backupId, String databaseHash, String objectsHash) {
		hash(databaseHash); hash(objectsHash);
		var state = journal.state(true);
		var backup = backup(backupId);
		if (!backup.databaseSha256().equals(databaseHash) || !backup.objectsSha256().equals(objectsHash)) throw new Blocked();
		requireQuiescent();
		if ("RESTORING".equals(state.state())) {
			requireOperation(state, "RESTORING", operation);
			if (!backupId.equals(state.backupId()) || !databaseHash.equals(state.backupSha256())) throw new Blocked();
			return state;
		}
		if (!"READY".equals(state.state())) throw new Blocked();
		var binding = journal.binding();
		if (!state.instanceId().equals(binding.instanceId()) || !journal.journalSchema().equals(binding.journalSchema())
				|| binding.sequence() > state.sequence() || binding.generation() > state.generation()) throw new Blocked();
		var generation = Math.addExact(state.generation(), 1);
		changed(jdbc.update("UPDATE " + journal.qualified() + ".recovery_instances"
			+ " SET state='RESTORING',generation=?,operation_id=?,backup_id=?,backup_sha256=?,updated_at=UTC_TIMESTAMP(6)"
			+ " WHERE instance_id=? AND state='READY'", generation, operation.toString(), backupId.toString(), databaseHash, state.instanceId().toString()));
		return journal.state();
	}

	@Transactional
	void objectsRestored(UUID operation, String hash) {
		hash(hash);
		var state = journal.state(true);
		requireOperation(state, "RESTORING", operation);
		requireQuiescent();
		if (!backup(state.backupId()).objectsSha256().equals(hash)) throw new Blocked();
		changed(jdbc.update("UPDATE " + journal.qualified() + ".recovery_instances SET restored_objects_sha256=?,updated_at=UTC_TIMESTAMP(6)"
			+ " WHERE instance_id=? AND operation_id=? AND state='RESTORING'", hash, state.instanceId().toString(), operation.toString()));
	}

	@Transactional
	State finishRestore(UUID operation, long sequence) {
		var state = journal.state(true);
		requireOperation(state, "RESTORING", operation);
		requireQuiescent();
		if (sequence != state.sequence() || !backup(state.backupId()).objectsSha256().equals(state.restoredObjectsSha256())) throw new Blocked();
		var incomplete = jdbc.queryForObject("""
			SELECT COUNT(*) FROM %s.recovery_deletions d
			JOIN assets a ON a.id=d.asset_id
			LEFT JOIN processing_jobs j ON j.owner_id=a.owner_id AND j.id=a.cleanup_job_id
			WHERE d.instance_id=? AND (a.owner_id<>d.owner_id OR a.delete_requested_at IS NULL OR a.derived_purged_at IS NULL
				OR j.id IS NULL OR j.state<>'COMPLETED' OR j.processor_version<>'deletion-v1')
			""".formatted(journal.qualified()), Long.class, state.instanceId().toString());
		if (incomplete == null || incomplete != 0) throw new Blocked();
		requireSettled();
		var binding = journal.binding();
		if (!state.instanceId().equals(binding.instanceId()) || !journal.journalSchema().equals(binding.journalSchema())
				|| binding.sequence() > state.sequence() || binding.generation() >= state.generation()) throw new Blocked();
		changed(jdbc.update("UPDATE recovery_binding SET applied_sequence=?,generation=? WHERE singleton_id=1 AND instance_id=?",
			state.sequence(), state.generation(), state.instanceId().toString()));
		changed(jdbc.update("UPDATE " + journal.qualified() + ".recovery_instances"
			+ " SET state='READY',operation_id=NULL,backup_id=NULL,backup_sha256=NULL,restored_objects_sha256=NULL,updated_at=UTC_TIMESTAMP(6)"
			+ " WHERE instance_id=? AND state='RESTORING' AND operation_id=?", state.instanceId().toString(), operation.toString()));
		return journal.state();
	}

	static void requireOperation(State state, String expected, UUID operation) {
		if (!expected.equals(state.state()) || !operation.equals(state.operationId())) throw new Blocked();
	}
	private static void hash(String hash) {
		if (hash == null || !hash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Expected a complete SHA-256 digest.");
	}
	private static void changed(int count) { if (count != 1) throw new Blocked(); }
}
