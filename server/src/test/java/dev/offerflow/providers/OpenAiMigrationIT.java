package dev.offerflow.providers;

import java.nio.file.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.*;

class OpenAiMigrationIT {
	@Test void v17PreservesAllOldColumnsChecksumsAndDemoUnknownReservationsWithoutInventingProviderState() throws Exception {
		var nonce = Objects.requireNonNull(System.getenv("OFFERFLOW_PROTOCOL_NONCE"));
		assertThat(nonce).matches("[a-f0-9]{12}");
		var url = Objects.requireNonNull(System.getenv("OFFERFLOW_TEST_DB_URL"));
		assertThat(url).startsWith("jdbc:mysql://127.0.0.1:33077/offerflow_agent_migrate_" + nonce + "?");
		var user = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_USER"));
		var password = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_PASSWORD"));
		var db = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
		assertThat(db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()", Integer.class)).isZero();
		Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("16").cleanDisabled(true).load().migrate();
		var owner = UUID.randomUUID().toString();
		var application = UUID.randomUUID().toString();
		var interview = UUID.randomUUID().toString();
		var asset = UUID.randomUUID().toString();
		var input = UUID.randomUUID().toString();
		var job = UUID.randomUUID().toString();
		var step = UUID.randomUUID().toString();
		var parse = UUID.randomUUID().toString();
		var run = UUID.randomUUID().toString();
		var reservation = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-protocol','unused-synthetic-hash','Synthetic migration','UTC','2026-01-01')", owner);
		db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic','Retained role','INTERVIEWING','2026-01-01','2026-01-02')", application, owner);
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Retained','COMPLETED','2026-01-01','2026-01-02')", interview, owner, application);
		db.update("""
			INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,kind,expected_bytes,object_key,
				upload_state,upload_token,sha256,received_bytes,version,created_at,updated_at,upload_expires_at)
			VALUES (?,?,?,?,'synthetic.pdf','PDF',100,?,'STORED',?,?,100,3,'2026-01-01','2026-01-02','2027-01-01')
			""", asset, owner, application, interview, "synthetic/" + UUID.randomUUID(), UUID.randomUUID().toString(), "a".repeat(64));
		db.update("INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at) VALUES (?,?,?,'{\"synthetic_fixture\":true}','2026-01-01')", input, owner, "b".repeat(64));
		db.update("""
			INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,request_id,created_at,updated_at)
			VALUES (?,?,'material.parse','demo-v1',?,1,?,'FAILED',?,'2026-01-01','2026-01-02')
			""", job, owner, input, "c".repeat(64), UUID.randomUUID().toString());
		db.update("""
			INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,attempt,max_attempts,generation,created_at,updated_at)
			VALUES (?,?,?,0,'material.parse','FAILED',3,3,3,'2026-01-01','2026-01-02')
			""", step, owner, job);
		db.update("""
			INSERT INTO material_parses (id,owner_id,asset_id,job_id,source_version,source_sha256,media_json,scenario,processor_version,quote_json,problem,created_at)
			VALUES (?,?,?,?,3,?,'{"format":"PDF","pages":1}','TIMEOUT_UNKNOWN','demo-v1',
				'{"currency":"DEMO_CREDIT","price_version":"demo-units-v1","unit_price_micros":1000000,"maximum_units":1}','TIMEOUT_UNKNOWN','2026-01-02')
			""", parse, owner, asset, job, "a".repeat(64));
		for (var key : List.of("legacy:global", "legacy:owner", "legacy:request")) {
			db.update("INSERT INTO usage_budgets (budget_key,owner_id,limit_micros,held_micros,call_limit,calls) VALUES (?,?,600000000,1000000,6,1)", key, owner);
		}
		db.update("""
			INSERT INTO usage_reservations (id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,
				global_key,owner_key,request_key,currency,price_version,unit_price_micros,maximum_units,reserved_micros,state,problem,created_at)
			VALUES (?,?,?,?,?,3,?,3,'legacy:global','legacy:owner','legacy:request','DEMO_CREDIT','demo-units-v1',
				1000000,1,1000000,'UNKNOWN','TIMEOUT_UNKNOWN','2026-01-02')
			""", reservation, owner, parse, job, step, UUID.randomUUID().toString());
		db.update("""
			INSERT INTO agent_runs (id,owner_id,application_id,interview_id,model_version,scenario,created_at,updated_at)
			VALUES (?,?,?,?,'demo-agent-v1','SUCCESS','2026-01-01','2026-01-02')
			""", run, owner, application, interview);
		var columns = new LinkedHashMap<String, String>();
		var rows = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : db.queryForList("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME", String.class)) {
			assertThat(table).matches("[a-zA-Z_]+");
			var names = db.queryForList("SELECT COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION", String.class, table);
			columns.put(table, String.join(",", names.stream().map(name -> "`" + name + "`").toList()));
			rows.put(table, db.queryForList("SELECT " + columns.get(table) + " FROM `" + table + "` ORDER BY 1"));
		}
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
		assertThat(checksums).hasSize(16);
		var flyway = Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("17").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		rows.forEach((table, before) -> assertThat(db.queryForList("SELECT " + columns.get(table) + " FROM `" + table + "` ORDER BY 1")).isEqualTo(before));
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL AND version<>'17' ORDER BY installed_rank")).isEqualTo(checksums);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_runs WHERE model_version='demo-agent-v1' AND quote_json IS NULL", Integer.class)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_actions WHERE provider_state_json IS NOT NULL", Integer.class)).isZero();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations WHERE state='UNKNOWN' AND currency='DEMO_CREDIT' AND reserved_micros=1000000 AND settled_micros IS NULL", Integer.class)).isEqualTo(1);
		constraint("ck_agent_model", () ->
			db.update("UPDATE agent_runs SET model_version='openai-review-v1' WHERE id=?", run));
		constraint("ck_parse_provider", () ->
			db.update("UPDATE material_parses SET processor_version='openai-file-v1',scenario='SUCCESS',quote_json='{\"currency\":\"USD\"}' WHERE id=?", parse));
		constraint("ck_usage_quote", () ->
			db.update("UPDATE usage_reservations SET currency='USD',unit_price_micros=1,maximum_units=1000000 WHERE id=?", reservation));
		rows.forEach((table, before) -> assertThat(db.queryForList("SELECT " + columns.get(table) + " FROM `" + table + "` ORDER BY 1")).isEqualTo(before));
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")).resolve("migration.json"),
			OpenAiFixture.JSON.writeValueAsString(Map.of("source_version", 16, "target_version", 17,
				"source", Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_SOURCE")),
				"fixture", "Synthetic SQL-only legacy rows; no completed review, original storage or recognition claim.",
				"prior_checksums", checksums, "retained_columns", columns,
				"retained_row_counts", rows.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, item -> item.getValue().size())),
				"unknown_demo_reservation_retained", true, "invalid_provider_updates_rejected", 3, "repeat_migrations", 0)),
			StandardOpenOption.CREATE_NEW);
	}

	private void constraint(String name, Runnable mutation) {
		assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(mutation::run).satisfies(failure -> {
			var cause = Objects.requireNonNull(failure.getSQLException());
			assertThat(cause.getErrorCode()).isEqualTo(3819);
			assertThat(cause.getMessage()).contains(name);
		});
	}
}
