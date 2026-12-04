package dev.offerflow.providers;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static dev.offerflow.providers.OpenAiFixture.JSON;
import static org.assertj.core.api.Assertions.*;

class DmxApiMigrationIT {
	@Test void v18PreservesV17UsdAndDemoRowsAndRejectsCrossProviderAndNullScopeUpdates() throws Exception {
		var nonce = Objects.requireNonNull(System.getenv("OFFERFLOW_PROTOCOL_NONCE"));
		assertThat(nonce).matches("[a-f0-9]{12}");
		var url = Objects.requireNonNull(System.getenv("OFFERFLOW_TEST_DB_URL"));
		assertThat(url).startsWith("jdbc:mysql://");
		var endpoint = URI.create(url.substring("jdbc:".length()));
		assertThat(endpoint.getHost()).isEqualTo("127.0.0.1");
		assertThat(endpoint.getPort()).isBetween(1024, 65535);
		assertThat(endpoint.getUserInfo()).isNull();
		assertThat(endpoint.getPath()).isEqualTo("/offerflow_dmx_upgrade_" + nonce);
		var user = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_USER"));
		var password = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_PASSWORD"));
		var db = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
		assertThat(db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()", Integer.class)).isZero();
		Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("17").cleanDisabled(true).load().migrate();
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
		var settings = new OpenAiSettings(OpenAiSettings.Mode.LOOPBACK, URI.create("http://127.0.0.1:6553/v1"), "synthetic-unused-key",
			"gpt-transcribe", "synthetic-responses-model", "SYNTHETIC_OLD_USD_POLICY", 6000L, 2_000_000L, 500_000L, 8_000_000L,
			16384, 2048, 1_000_000L, 20_000_000L, 100_000_000L, false, null, null);
		var quote = settings.reviewQuote(JSON);
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'dmx-upgrade','unused-synthetic-hash','Synthetic migration','UTC','2026-01-01')", owner);
		db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Synthetic','Retained role','INTERVIEWING','2026-01-01','2026-12-04')", application, owner);
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Retained','COMPLETED','2026-01-01','2026-12-04')", interview, owner, application);
		db.update("""
			INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,kind,expected_bytes,object_key,
				upload_state,upload_token,sha256,received_bytes,version,created_at,updated_at,upload_expires_at)
			VALUES (?,?,?,?,'synthetic.pdf','PDF',100,?,'STORED',?,?,100,3,'2026-01-01','2026-12-04','2027-01-01')
			""", asset, owner, application, interview, "synthetic/" + UUID.randomUUID(), UUID.randomUUID().toString(), "a".repeat(64));
		db.update("INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at) VALUES (?,?,?,'{\"synthetic_fixture\":true}','2026-12-04')", input, owner, "b".repeat(64));
		db.update("""
			INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,request_id,created_at,updated_at)
			VALUES (?,?,'material.parse','openai-file-v1',?,1,?,'FAILED',?,'2026-12-04','2026-12-04')
			""", job, owner, input, "c".repeat(64), UUID.randomUUID().toString());
		db.update("""
			INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,attempt,max_attempts,generation,created_at,updated_at)
			VALUES (?,?,?,0,'material.parse','FAILED',1,3,1,'2026-12-04','2026-12-04')
			""", step, owner, job);
		db.update("""
			INSERT INTO material_parses (id,owner_id,asset_id,job_id,source_version,source_sha256,media_json,scenario,processor_version,quote_json,problem,created_at)
			VALUES (?,?,?,?,3,?,'{"format":"PDF","pages":1}','SUCCESS','openai-file-v1',?,'TIMEOUT_UNKNOWN','2026-12-04')
			""", parse, owner, asset, job, "a".repeat(64), JSON.writeValueAsString(quote));
		for (var key : List.of("openai-loopback:global:2026-12-04", "openai-loopback:owner:" + owner + ":2026-12-04", "openai-loopback:request:" + parse)) {
			db.update("INSERT INTO usage_budgets (budget_key,owner_id,limit_micros,held_micros,call_limit,calls) VALUES (?,?,1000000,49152,6,1)", key, owner);
		}
		db.update("""
			INSERT INTO usage_reservations (id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,
				global_key,owner_key,request_key,currency,price_version,unit_price_micros,maximum_units,reserved_micros,state,problem,created_at)
			VALUES (?,?,?,?,?,1,?,1,?,?,?,'USD',?,1,49152,49152,'UNKNOWN','TIMEOUT_UNKNOWN','2026-12-04')
			""", reservation, owner, parse, job, step, UUID.randomUUID().toString(), "openai-loopback:global:2026-12-04",
			"openai-loopback:owner:" + owner + ":2026-12-04", "openai-loopback:request:" + parse, quote.priceVersion());
		db.update("""
			INSERT INTO agent_runs (id,owner_id,application_id,interview_id,model_version,scenario,quote_json,created_at,updated_at)
			VALUES (?,?,?,?,'openai-review-v1','SUCCESS',?,'2026-12-04','2026-12-04')
			""", run, owner, application, interview, JSON.writeValueAsString(quote));
		db.update("""
			INSERT INTO agent_runs (id,owner_id,application_id,interview_id,model_version,scenario,created_at,updated_at)
			VALUES (?,?,?,?,'demo-agent-v1','SUCCESS','2026-12-04','2026-12-04')
			""", UUID.randomUUID().toString(), owner, application, interview);
		var tables = db.queryForList("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME", String.class);
		var before = snapshot(db, tables);
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
		assertThat(checksums).hasSize(17);
		var flyway = Flyway.configure().dataSource(url, user, password).locations("classpath:db/migration").target("18").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		assertThat(snapshot(db, tables)).isEqualTo(before);
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL AND version<>'18' ORDER BY installed_rank")).isEqualTo(checksums);
		constraint("ck_agent_model", () -> db.update("UPDATE agent_runs SET model_version='dmxapi-review-v1' WHERE id=?", run));
		constraint("ck_agent_model", () -> db.update("UPDATE agent_runs SET model_version='dmxapi-review-v1',quote_json='{\"currency\":\"CNY\"}' WHERE id=?", run));
		constraint("ck_parse_provider", () -> db.update("UPDATE material_parses SET processor_version='dmxapi-audio-v1' WHERE id=?", parse));
		constraint("ck_parse_provider", () -> db.update("UPDATE material_parses SET processor_version='dmxapi-audio-v1',quote_json='{\"currency\":\"CNY\",\"scope\":null}' WHERE id=?", parse));
		constraint("ck_usage_quote", () -> db.update("UPDATE usage_reservations SET currency='CNY' WHERE id=?", reservation));
		constraint("ck_usage_quote", () -> db.update("UPDATE usage_reservations SET price_version=? WHERE id=?", "dmxapi-" + "d".repeat(40), reservation));
		assertThat(snapshot(db, tables)).isEqualTo(before);
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")).resolve("dmx-migration.json"),
			JSON.writeValueAsString(Map.of("source_version", 17, "target_version", 18,
				"source", Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_SOURCE")),
				"fixture", "SQL-only retained USD UNKNOWN and DEMO rows; no original storage, credentials or model calls.",
				"prior_checksums", checksums, "retained_rows", before, "invalid_updates_rejected", 6, "repeat_migrations", 0)),
			StandardOpenOption.CREATE_NEW);
	}

	private static Map<String, List<Map<String, Object>>> snapshot(JdbcTemplate db, List<String> tables) {
		var rows = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : tables) {
			assertThat(table).matches("[a-zA-Z_]+");
			rows.put(table, db.queryForList("SELECT * FROM `" + table + "` ORDER BY 1"));
		}
		return rows;
	}
	private static void constraint(String name, Runnable mutation) {
		assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(mutation::run).satisfies(failure -> {
			var cause = Objects.requireNonNull(failure.getSQLException());
			assertThat(cause.getErrorCode()).isEqualTo(3819);
			assertThat(cause.getMessage()).contains(name);
		});
	}
}
