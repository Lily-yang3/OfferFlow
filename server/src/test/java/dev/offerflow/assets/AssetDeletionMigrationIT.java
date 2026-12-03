package dev.offerflow.assets;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

/** Raw SQL preservation fixtures, not evidence that an old parsing job produced a valid result. */
@SpringBootTest
@ActiveProfiles("integration")
class AssetDeletionMigrationIT {
	@Value("${spring.datasource.url}") String sourceUrl;
	@Value("${spring.datasource.username}") String username;
	@Value("${spring.datasource.password}") String password;

	@ParameterizedTest
	@ValueSource(ints = {12, 13})
	void upgradesPreserveV11DataAndDoNotInventDerivedCleanupForOldOriginalOnlyDeletion(int target) throws Exception {
		assertThat(sourceUrl).matches("jdbc:mysql://127\\.0\\.0\\.1:33077/offerflow_upgrade_parsingcore_[a-f0-9]{12}\\?.*");
		var schema = "offerflow_upgrade_deletion_" + UUID.randomUUID().toString().replace("-", "");
		var admin = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		admin.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replaceFirst("/offerflow_upgrade_parsingcore_[a-f0-9]{12}\\?", "/" + schema + "?");
		try {
			Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("11").cleanDisabled(true).load().migrate();
			var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
			var owner = id(); var application = id(); var interview = id(); var live = id(); var deleted = id();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'cleanup-upgrade','unused-synthetic-hash','Synthetic user','UTC','2026-01-01')", owner);
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Retained','Synthetic role','INTERVIEWING','2026-01-01','2026-01-02')", application, owner);
			db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Synthetic round','COMPLETED','2026-01-01','2026-01-02')", interview, owner, application);
			var cleanup = job(db, owner, "asset.cleanup", "original-v1", "COMPLETED",
				"{\"asset_id\":\"" + deleted + "\",\"strategy\":\"" + UploadPolicy.CLEANUP_STRATEGY + "\",\"retained_bytes\":0,\"marker_present\":true}");
			for (var asset : List.of(live, deleted)) {
				var deleting = asset.equals(deleted);
				db.update("""
					INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,kind,expected_bytes,
					object_key,cleanup_job_id,delete_requested_at,created_at,updated_at,upload_expires_at)
					VALUES (?,?,?,?,?,'PDF',100,?,?,?,'2026-01-01','2026-01-02','2027-01-01')
					""", asset, owner, application, interview, deleting ? "synthetic-private-old.pdf" : "retained-live.pdf",
					"originals/" + owner + "/" + asset, deleting ? cleanup.get("job") : null, deleting ? "2026-01-02" : null);
			}
			db.update("INSERT INTO asset_runs (id,owner_id,asset_id,purpose,run_number,job_id,created_at) VALUES (?,?,?,'CLEANUP',1,?,'2026-01-02')",
				id(), owner, deleted, cleanup.get("job"));
			var parseJob = job(db, owner, "material.parse", "demo-v1", "FAILED", null);
			var parse = id();
			db.update("""
				INSERT INTO material_parses (id,owner_id,asset_id,job_id,source_version,source_sha256,media_json,
				scenario,processor_version,quote_json,problem,created_at)
				VALUES (?,?,?,?,0,?,'{"synthetic_private_media":"preserve until real cleanup"}',
				'TIMEOUT_UNKNOWN','demo-v1','{"currency":"DEMO_CREDIT","price_version":"demo-units-v1","unit_price_micros":1000000,"maximum_units":1}',
				'TIMEOUT_UNKNOWN','2026-01-02')
				""", parse, owner, deleted, parseJob.get("job"), "a".repeat(64));
			for (var key : List.of("legacy:global", "legacy:owner", "legacy:request")) {
				db.update("INSERT INTO usage_budgets (budget_key,owner_id,limit_micros,held_micros,call_limit,calls) VALUES (?,?,600000000,1000000,6,1)", key, owner);
			}
			db.update("""
				INSERT INTO usage_reservations (id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,
				global_key,owner_key,request_key,currency,price_version,unit_price_micros,maximum_units,reserved_micros,
				state,problem,created_at)
				VALUES (?,?,?,?,?,1,?,1,'legacy:global','legacy:owner','legacy:request','DEMO_CREDIT','demo-units-v1',
				1000000,1,1000000,'UNKNOWN','TIMEOUT_UNKNOWN','2026-01-02')
				""", id(), owner, parse, parseJob.get("job"), parseJob.get("step"), id());
			var document = id(); var revision = id(); var fragment = id();
			db.update("INSERT INTO evidence_documents (id,owner_id,asset_id,version,created_at,updated_at) VALUES (?,?,?,1,'2026-01-02','2026-01-02')", document, owner, deleted);
			db.update("""
				INSERT INTO evidence_revisions (id,owner_id,document_id,asset_id,parse_id,version,source_version,
				source_sha256,processor_version,simulated,checkpoint_sha256,content_sha256,change_kind,reason,created_at)
				VALUES (?,?,?,?,?,1,0,?,'demo-v1',TRUE,?,?,'PARSE_IMPORT','Synthetic private revision reason','2026-01-02')
				""", revision, owner, document, deleted, parse, "a".repeat(64), "b".repeat(64), "c".repeat(64));
			db.update("INSERT INTO evidence_fragments (id,owner_id,document_id,asset_id,parse_id,segment_id,position) VALUES (?,?,?,?,?,'synthetic',1)",
				fragment, owner, document, deleted, parse);
			db.update("""
				INSERT INTO evidence_bodies (owner_id,revision_id,document_id,parse_id,evidence_id,content,unrecognized)
				VALUES (?,?,?,?,?,'Synthetic private revision body',FALSE)
				""", owner, revision, document, parse, fragment);

			var columns = new LinkedHashMap<String, List<String>>();
			var before = new LinkedHashMap<String, List<Map<String, Object>>>();
			for (var table : db.queryForList("""
					SELECT TABLE_NAME FROM information_schema.tables
					WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME
					""", String.class)) {
				assertThat(table).matches("[a-zA-Z_]+");
				columns.put(table, db.queryForList("""
					SELECT COLUMN_NAME FROM information_schema.columns
					WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION
					""", String.class, table));
				before.put(table, db.queryForList("SELECT * FROM `" + table + "` ORDER BY 1"));
			}
			var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
			assertThat(checksums).hasSize(11);
			var upgraded = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target(Integer.toString(target)).cleanDisabled(true).load();
			assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(target - 11);
			before.forEach((table, rows) -> {
				columns.get(table).forEach(column -> assertThat(column).matches("[a-zA-Z_][a-zA-Z0-9_]*"));
				var selection = String.join(",", columns.get(table).stream().map(column -> "`" + column + "`").toList());
				assertThat(db.queryForList("SELECT " + selection + " FROM `" + table + "` ORDER BY 1")).isEqualTo(rows);
			});
			assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version NOT IN ('12','13') AND version IS NOT NULL ORDER BY installed_rank")).isEqualTo(checksums);
			assertThat(db.queryForObject("SELECT COUNT(*) FROM assets WHERE derived_purged_at IS NOT NULL", Integer.class)).isZero();
			assertThat(db.queryForObject("SELECT COUNT(*) FROM assets WHERE delete_requested_at IS NOT NULL AND derived_purged_at IS NULL", Integer.class)).isEqualTo(1);
			assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(() ->
				db.update("UPDATE assets SET derived_purged_at=UTC_TIMESTAMP(6) WHERE id=?", live))
				.satisfies(failure -> {
					Assertions.assertNotNull(failure.getSQLException());
					assertThat(failure.getSQLException().getErrorCode()).isEqualTo(3819);
					assertThat(failure.getSQLException().getMessage()).contains("ck_asset_derived_cleanup");
				});
			assertThat(upgraded.migrate().migrationsExecuted).isZero();
			var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(before.toString().getBytes(StandardCharsets.UTF_8)));
			Files.writeString(Path.of("target/deletion-upgrade-v" + target + "-evidence.json"), JsonMapper.builder().build().writeValueAsString(Map.of(
				"source", 11, "target", target, "retained_tables", before.size(),
				"retained_rows", before.values().stream().mapToInt(List::size).sum(), "unchanged_prior_checksums", 11,
				"legacy_deletion_needs_derived_cleanup", 1, "invented_cleanup_markers", 0,
				"legacy_rows", "explicit raw synthetic SQL fixtures", "snapshot_sha256", digest)));
		} finally { admin.execute("DROP DATABASE `" + schema + "`"); }
	}

	private static Map<String, String> job(JdbcTemplate db, String owner, String operation, String processor, String state, String result) {
		var job = id(); var input = id(); var step = id();
		db.update("INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at) VALUES (?,?,?,'{\"synthetic_private_input\":\"preserve until real cleanup\"}','2026-01-01')",
			input, owner, (id().replace("-", "") + id().replace("-", "")));
		db.update("""
			INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,
			definition_hash,state,request_id,created_at,updated_at) VALUES (?,?,?,?,?,1,?,?,?,'2026-01-01','2026-01-02')
			""", job, owner, operation, processor, input, "d".repeat(64), state, id());
		db.update("""
			INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,attempt,max_attempts,generation,result_id,result_json,created_at,updated_at)
			VALUES (?,?,?,0,?,?,1,3,1,?,?,'2026-01-01','2026-01-02')
			""", step, owner, job, operation, state, result == null ? null : id(), result);
		return Map.of("job", job, "input", input, "step", step);
	}

	private static String id() { return UUID.randomUUID().toString(); }
}
