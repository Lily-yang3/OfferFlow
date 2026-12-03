package dev.offerflow.evidence;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
class EvidenceMigrationIT {
	@Value("${spring.datasource.url}") String sourceUrl;
	@Value("${spring.datasource.username}") String username;
	@Value("${spring.datasource.password}") String password;

	@Test void v11PreservesAllV10RowsIncludingParsingHistoryAndUnknownUsageWithoutInventingEvidence() throws Exception {
		assertThat(sourceUrl).matches("jdbc:mysql://127\\.0\\.0\\.1:33077/offerflow_upgrade_parsingcore_[a-f0-9]{12}\\?.*");
		var schema = "offerflow_upgrade_evidence_" + UUID.randomUUID().toString().replace("-", "");
		var admin = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		admin.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replaceFirst("/offerflow_upgrade_parsingcore_[a-f0-9]{12}\\?", "/" + schema + "?");
		try {
			Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("10").cleanDisabled(true).load().migrate();
			var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
			var owner = UUID.randomUUID().toString();
			var application = UUID.randomUUID().toString();
			var interview = UUID.randomUUID().toString();
			var asset = UUID.randomUUID().toString();
			var input = UUID.randomUUID().toString();
			var job = UUID.randomUUID().toString();
			var step = UUID.randomUUID().toString();
			var parse = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-evidence','unused-synthetic-hash','Synthetic user','America/New_York','2026-01-01')", owner);
			db.update("INSERT INTO calendar_state (owner_id,revision,time_zone,time_zone_confirmed) VALUES (?,7,'America/New_York',TRUE)", owner);
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,version,created_at,updated_at) VALUES (?,?,'Retained','Synthetic role','INTERVIEWING',3,'2026-01-01','2026-01-02')", application, owner);
			db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,version,created_at,updated_at) VALUES (?,?,?,'Retained round','COMPLETED',2,'2026-01-01','2026-01-02')", interview, owner, application);
			db.update("""
				INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,declared_content_type,kind,expected_bytes,
				object_key,upload_state,upload_token,sha256,received_bytes,version,created_at,updated_at,upload_expires_at)
				VALUES (?,?,?,?,'retained.pdf','application/pdf','PDF',100,?,'STORED',?,?,100,3,'2026-01-01','2026-01-02','2027-01-01')
				""", asset, owner, application, interview, "synthetic/" + UUID.randomUUID(), UUID.randomUUID().toString(), "a".repeat(64));
			db.update("INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at) VALUES (?,?,?,'{\"synthetic_legacy_fixture\":true}','2026-01-01')",
				input, owner, "b".repeat(64));
			db.update("""
				INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,
				definition_hash,state,version,request_id,created_at,updated_at)
				VALUES (?,?,'material.parse','demo-v1',?,1,?,'FAILED',4,?,'2026-01-01','2026-01-02')
				""", job, owner, input, "c".repeat(64), UUID.randomUUID().toString());
			db.update("""
				INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,attempt,max_attempts,generation,created_at,updated_at)
				VALUES (?,?,?,0,'material.parse','FAILED',3,3,3,'2026-01-01','2026-01-02')
				""", step, owner, job);
			db.update("""
				INSERT INTO material_parses (id,owner_id,asset_id,job_id,source_version,source_sha256,media_json,
				scenario,processor_version,quote_json,problem,created_at)
				VALUES (?,?,?,?,3,?,'{"format":"PDF","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","bytes":100,"duration_millis":null,"width":null,"height":null,"pages":1}',
				'TIMEOUT_UNKNOWN','demo-v1','{"currency":"DEMO_CREDIT","price_version":"demo-units-v1","unit_price_micros":1000000,"maximum_units":1}',
				'TIMEOUT_UNKNOWN','2026-01-02')
				""", parse, owner, asset, job, "a".repeat(64));
			for (var key : List.of("legacy:global", "legacy:owner", "legacy:request")) {
				db.update("INSERT INTO usage_budgets (budget_key,owner_id,limit_micros,held_micros,call_limit,calls) VALUES (?,?,600000000,1000000,6,1)", key, owner);
			}
			db.update("""
				INSERT INTO usage_reservations (id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,
				global_key,owner_key,request_key,currency,price_version,unit_price_micros,maximum_units,reserved_micros,
				state,problem,created_at)
				VALUES (?,?,?,?,?,3,?,3,'legacy:global','legacy:owner','legacy:request','DEMO_CREDIT','demo-units-v1',
				1000000,1,1000000,'UNKNOWN','TIMEOUT_UNKNOWN','2026-01-02')
				""", UUID.randomUUID().toString(), owner, parse, job, step, UUID.randomUUID().toString());
			var before = new LinkedHashMap<String, List<Map<String, Object>>>();
			for (var table : db.queryForList("""
					SELECT TABLE_NAME FROM information_schema.tables
					WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME
					""", String.class)) {
				assertThat(table).matches("[a-zA-Z_]+");
				before.put(table, db.queryForList("SELECT * FROM `" + table + "` ORDER BY 1"));
			}
			var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
			assertThat(checksums).hasSize(10);
			var upgraded = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("11").cleanDisabled(true).load();
			assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
			before.forEach((table, rows) -> assertThat(db.queryForList("SELECT * FROM `" + table + "` ORDER BY 1")).isEqualTo(rows));
			assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version<>'11' AND version IS NOT NULL ORDER BY installed_rank")).isEqualTo(checksums);
			for (var table : List.of("evidence_documents", "evidence_revisions", "evidence_fragments", "evidence_bodies")) {
				assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).isZero();
			}
			assertThat(upgraded.migrate().migrationsExecuted).isZero();
			var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(before.toString().getBytes(StandardCharsets.UTF_8)));
			Files.writeString(Path.of("target/evidence-upgrade-evidence.txt"), "source=10\ntarget=11\nretained_tables="
				+ before.size() + "\nretained_rows=" + before.values().stream().mapToInt(List::size).sum()
				+ "\nunchanged_prior_checksums=10\nnew_empty_tables=4\nlegacy_rows=explicit_synthetic_sql_fixtures\nsnapshot_sha256=" + digest + "\n");
		} finally { admin.execute("DROP DATABASE `" + schema + "`"); }
	}
}
