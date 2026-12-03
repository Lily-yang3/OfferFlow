package dev.offerflow.agents;

import java.nio.file.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class AgentMigrationIT {
	@Test void v12AndV13PreserveV11DataUnknownUsageAndAllPriorMigrationChecksums() throws Exception {
		var url = System.getenv("OFFERFLOW_TEST_DB_URL");
		assertThat(url).matches("jdbc:mysql://127\\.0\\.0\\.1:33077/offerflow_(?:upgrade_)?agent_migrate_[a-f0-9]{12}\\?.*");
		var user = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_USER"), "Explicit migration-test database user is required");
		var password = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_PASSWORD"), "Explicit migration-test database password is required");
		var db = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
		Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("11").cleanDisabled(true).load().migrate();
		var owner = UUID.randomUUID().toString();
		var application = UUID.randomUUID().toString();
		var interview = UUID.randomUUID().toString();
		var asset = UUID.randomUUID().toString();
		var input = UUID.randomUUID().toString();
		var job = UUID.randomUUID().toString();
		var step = UUID.randomUUID().toString();
		var parse = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-agent','unused-synthetic-hash','Synthetic migration','UTC','2026-01-01')", owner);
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
			""", UUID.randomUUID().toString(), owner, parse, job, step, UUID.randomUUID().toString());
		var columns = new LinkedHashMap<String, String>();
		var rows = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : db.queryForList("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME", String.class)) {
			assertThat(table).matches("[a-zA-Z_]+");
			var names = db.queryForList("SELECT COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION", String.class, table);
			columns.put(table, String.join(",", names.stream().map(name -> "`" + name + "`").toList()));
			rows.put(table, db.queryForList("SELECT " + columns.get(table) + " FROM `" + table + "` ORDER BY 1"));
		}
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
		assertThat(checksums).hasSize(11);
		var flyway = Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("13").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
		rows.forEach((table, before) -> assertThat(db.queryForList("SELECT " + columns.get(table) + " FROM `" + table + "` ORDER BY 1")).isEqualTo(before));
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL AND version NOT IN ('12','13') ORDER BY installed_rank")).isEqualTo(checksums);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM assets WHERE derived_purged_at IS NOT NULL", Integer.class)).isZero();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM usage_reservations WHERE parse_id IS NOT NULL AND agent_run_id IS NULL AND call_index=0 AND state='UNKNOWN' AND reserved_micros=1000000", Integer.class)).isEqualTo(1);
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")).resolve("migration.json"), JsonMapper.builder().build().writeValueAsString(Map.of(
			"source", 11, "target", 13, "executed_migrations", List.of(12, 13), "invented_cleanup_markers", 0,
			"prior_checksums_unchanged", 11, "retained_tables", rows.size(), "retained_rows", rows.values().stream().mapToInt(List::size).sum(),
			"legacy_unknown_reservation_preserved", true, "repeat_migrate_executed", 0)));
	}
}
