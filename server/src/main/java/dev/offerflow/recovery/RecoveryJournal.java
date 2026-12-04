package dev.offerflow.recovery;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import dev.offerflow.assets.AssetModels.Row;

@Service
@DependsOnDatabaseInitialization
public class RecoveryJournal {
	public static final class Blocked extends IllegalStateException {
		private static final long serialVersionUID = 1L;
		public Blocked() { super("Recovery metadata is unavailable, behind or quarantined; explicit managed recovery is required."); }
	}
	public record Binding(UUID instanceId, String journalSchema, long sequence, long generation) {}
	public record State(UUID instanceId, String database, String state, long sequence, long generation,
		UUID operationId, UUID backupId, String backupSha256, String restoredObjectsSha256) {}
	public record Deletion(UUID assetId, UUID ownerId, long sequence, Instant requestedAt) {}
	private static final Logger log = LoggerFactory.getLogger(RecoveryJournal.class);
	private final JdbcTemplate jdbc;
	private final String schema;
	private final String database;

	public RecoveryJournal(DataSource dataSource,
			@Value("${offerflow.recovery.journal-schema:}") String schema,
			@Value("${offerflow.recovery.command:false}") boolean command,
			ApplicationContext context) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.database = identifier(jdbc.queryForObject("SELECT DATABASE()", String.class));
		this.schema = schema.isEmpty() ? "" : identifier(schema);
		if (database.equals(this.schema) || (command && context instanceof WebApplicationContext)) throw new Blocked();
		if (!command) assertReady();
		if (this.schema.isEmpty()) {
			log.atWarn().addKeyValue("event", "recovery_unmanaged")
				.log("This development database is not configured for managed backup recovery.");
		}
	}

	public static String identifier(String value) {
		if (value == null || !value.matches("[a-z][a-z0-9_]{0,63}")
				|| List.of("mysql", "sys", "information_schema", "performance_schema").contains(value)) {
			throw new IllegalArgumentException("A non-system lowercase database identifier is required.");
		}
		return value;
	}

	public String journalSchema() { return schema; }
	public String database() { return database; }

	public Binding binding() { return binding(false); }

	private Binding binding(boolean lock) {
		return jdbc.queryForObject("""
			SELECT instance_id,journal_schema,applied_sequence,generation FROM recovery_binding WHERE singleton_id=1
			""" + (lock ? " FOR UPDATE" : ""), (row, index) -> new Binding(uuid(row.getString(1)), row.getString(2), row.getLong(3), row.getLong(4)));
	}

	public void assertReady() {
		if (schema.isEmpty()) {
			if (binding().instanceId() != null) throw new Blocked();
			return;
		}
		var ready = jdbc.queryForObject("""
			SELECT COUNT(*) FROM recovery_binding b JOIN %s.recovery_instances i ON i.instance_id=b.instance_id
			WHERE b.singleton_id=1 AND b.journal_schema=? AND i.database_name=? AND i.format_version=1
				AND i.state='READY' AND i.sequence_no=b.applied_sequence AND i.generation=b.generation
			""".formatted(qualified()), Integer.class, schema, database);
		if (ready == null || ready != 1) throw new Blocked();
	}

	public boolean usageReconciliationRequired() {
		assertReady();
		// Business backups cannot recover later charges. Dates/configuration cannot repair that gap.
		return !schema.isEmpty() && state().generation() > 0;
	}

	public State state() { return state(false); }

	State state(boolean lock) {
		var rows = jdbc.query("""
			SELECT instance_id,database_name,state,sequence_no,generation,operation_id,backup_id,backup_sha256,restored_objects_sha256
			FROM %s.recovery_instances WHERE database_name=? AND format_version=1
			""".formatted(qualified()) + (lock ? " FOR UPDATE" : ""), (row, index) -> new State(
				UUID.fromString(row.getString(1)), row.getString(2), row.getString(3), row.getLong(4),
				row.getLong(5), uuid(row.getString(6)), uuid(row.getString(7)), row.getString(8), row.getString(9)), database);
		if (rows.size() != 1) throw new Blocked();
		return rows.getFirst();
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void record(Row asset) {
		if (asset.deleteRequestedAt() == null) throw new IllegalStateException("A deletion journal requires a tombstone.");
		if (schema.isEmpty()) {
			assertReady();
			return;
		}
		var state = state(true);
		var binding = binding(true);
		if (!"READY".equals(state.state()) || !matches(binding, state)
				|| binding.sequence() != state.sequence()) throw new Blocked();
		var previous = deletion(state.instanceId(), asset.id(), true);
		if (previous != null) {
			if (!previous.ownerId().equals(asset.ownerId()) || !previous.requestedAt().equals(asset.deleteRequestedAt())) {
				throw new IllegalStateException("A deletion identity cannot be replaced.");
			}
			return;
		}
		var next = Math.addExact(state.sequence(), 1);
		jdbc.update("""
			INSERT INTO %s.recovery_deletions (instance_id,asset_id,owner_id,sequence_no,requested_at)
			VALUES (?,?,?,?,?)
			""".formatted(qualified()), state.instanceId().toString(), asset.id().toString(),
			asset.ownerId().toString(), next, Timestamp.from(asset.deleteRequestedAt()));
		changed(jdbc.update("UPDATE " + qualified() + ".recovery_instances SET sequence_no=?,updated_at=UTC_TIMESTAMP(6)"
			+ " WHERE instance_id=? AND sequence_no=? AND state='READY'", next, state.instanceId().toString(), state.sequence()));
		changed(jdbc.update("UPDATE recovery_binding SET applied_sequence=? WHERE singleton_id=1 AND instance_id=?"
			+ " AND applied_sequence=? AND generation=?", next, state.instanceId().toString(), state.sequence(), state.generation()));
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public Deletion authorizeReplay(UUID operation, UUID owner, UUID asset) {
		var state = state(false);
		if (!"RESTORING".equals(state.state()) || !operation.equals(state.operationId())) throw new Blocked();
		var binding = binding();
		if (!schema.equals(binding.journalSchema()) || !state.instanceId().equals(binding.instanceId())) throw new Blocked();
		var deletion = deletion(state.instanceId(), asset, false);
		if (deletion == null || !owner.equals(deletion.ownerId())) throw new Blocked();
		return deletion;
	}

	public List<Deletion> deletions(long after, int limit) {
		if (after < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid deletion journal page.");
		var state = state();
		return jdbc.query("""
			SELECT asset_id,owner_id,sequence_no,requested_at FROM %s.recovery_deletions
			WHERE instance_id=? AND sequence_no>? ORDER BY sequence_no LIMIT ?
			""".formatted(qualified()), (row, index) -> new Deletion(UUID.fromString(row.getString(1)),
				UUID.fromString(row.getString(2)), row.getLong(3), row.getTimestamp(4).toInstant()),
			state.instanceId().toString(), after, limit);
	}

	public boolean deleted(UUID owner, UUID asset) {
		var deletion = deletion(state().instanceId(), asset, false);
		if (deletion != null && !owner.equals(deletion.ownerId())) throw new Blocked();
		return deletion != null;
	}

	private Deletion deletion(UUID instance, UUID asset, boolean lock) {
		var rows = jdbc.query("""
			SELECT asset_id,owner_id,sequence_no,requested_at FROM %s.recovery_deletions
			WHERE instance_id=? AND asset_id=?
			""".formatted(qualified()) + (lock ? " FOR SHARE" : ""), (row, index) -> new Deletion(UUID.fromString(row.getString(1)),
				UUID.fromString(row.getString(2)), row.getLong(3), row.getTimestamp(4).toInstant()),
			instance.toString(), asset.toString());
		return rows.isEmpty() ? null : rows.getFirst();
	}

	private boolean matches(Binding binding, State state) {
		return schema.equals(binding.journalSchema()) && state.instanceId().equals(binding.instanceId())
			&& state.generation() == binding.generation();
	}
	String qualified() {
		if (schema.isEmpty()) throw new Blocked();
		return "`" + schema + "`";
	}
	private static UUID uuid(String value) { return value == null ? null : UUID.fromString(value); }
	private static void changed(int count) { if (count != 1) throw new Blocked(); }
}
