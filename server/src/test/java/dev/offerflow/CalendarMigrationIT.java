package dev.offerflow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
class CalendarMigrationIT {
	@Value("${spring.datasource.url}") String sourceUrl;
	@Value("${spring.datasource.username}") String username;
	@Value("${spring.datasource.password}") String password;

	@Test
	void upgradePreservesSixLegacyApplicationsSnapshotsRoundsAndUtcSettings() throws Exception {
		assertThat(sourceUrl).startsWith("jdbc:mysql://127.0.0.1:").contains("/offerflow_test?").doesNotContain(":33067/");
		var schema = "offerflow_upgrade_" + UUID.randomUUID().toString().replace("-", "");
		var root = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		root.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replace("/offerflow_test?", "/" + schema + "?");
		var legacy = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("1").cleanDisabled(true).load();
		legacy.migrate();
		var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
		var owner = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id, username, password_hash, display_name, time_zone, created_at) VALUES (?, 'legacy-synthetic', 'unused-synthetic-hash', 'Synthetic legacy user', 'UTC', '2026-01-01')", owner);
		var otherZone = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id, username, password_hash, display_name, time_zone, created_at) VALUES (?, 'legacy-other-zone', 'unused-synthetic-hash', 'Other legacy zone', 'America/New_York', '2026-01-01')", otherZone);
		for (var number = 0; number < 6; number++) {
			var id = UUID.randomUUID().toString();
			var jd = UUID.randomUUID().toString();
			var resume = UUID.randomUUID().toString();
			db.update("INSERT INTO applications (id, owner_id, company_name, job_title, stage, follow_up_date, created_at, updated_at) VALUES (?, ?, ?, 'Synthetic role', 'INTERVIEWING', '2026-12-01', '2026-01-01', '2026-01-01')", id, owner, "Legacy sample " + number);
			db.update("INSERT INTO jd_snapshots (id, owner_id, content, created_at) VALUES (?, ?, 'Original JD snapshot', '2026-01-01')", jd, owner);
			db.update("INSERT INTO resume_versions (id, owner_id, content, created_at) VALUES (?, ?, 'Original resume snapshot', '2026-01-01')", resume, owner);
			db.update("INSERT INTO application_material_versions (owner_id, application_id, revision, jd_snapshot_id, resume_version_id, created_at) VALUES (?, ?, 1, ?, ?, '2026-01-01')", owner, id, jd, resume);
			db.update("INSERT INTO interviews (id, owner_id, application_id, round_name, status, created_at, updated_at) VALUES (?, ?, ?, 'Legacy round', 'PLANNED', '2026-01-01', '2026-01-01')", UUID.randomUUID().toString(), owner, id);
		}
		var before = snapshot(db);
		var checksum = db.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '1'", Integer.class);
		var upgraded = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("3").cleanDisabled(true).load();
		assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(2);
		assertThat(snapshot(db)).isEqualTo(before);
		assertThat(db.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '1'", Integer.class)).isEqualTo(checksum);
		assertThat(db.queryForObject("SELECT time_zone FROM users WHERE id = ?", String.class, owner)).isEqualTo("UTC");
		assertThat(db.queryForObject("SELECT time_zone FROM calendar_state WHERE owner_id = ?", String.class, owner)).isEqualTo("UTC");
		assertThat(db.queryForObject("SELECT time_zone FROM calendar_state WHERE owner_id = ?", String.class, otherZone)).isEqualTo("America/New_York");
		assertThat(db.queryForObject("SELECT revision FROM calendar_state WHERE owner_id = ?", Long.class, owner)).isZero();
		assertThat(db.queryForObject("SELECT time_zone_confirmed FROM calendar_state WHERE owner_id = ?", Boolean.class, owner)).isFalse();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM calendar_events", Long.class)).isZero();
		assertThat(upgraded.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of("target/upgrade-schema.txt"), schema + "\n");
	}

	@Test
	void learningUpgradePreservesExistingCalendarVersionsBookingsAndAppliedChecksums() throws Exception {
		assertThat(sourceUrl).startsWith("jdbc:mysql://127.0.0.1:").contains("/offerflow_test?").doesNotContain(":33067/");
		var schema = "offerflow_upgrade_learning_" + UUID.randomUUID().toString().replace("-", "");
		var root = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		root.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replace("/offerflow_test?", "/" + schema + "?");
		Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("3").cleanDisabled(true).load().migrate();
		var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
		var owner = UUID.randomUUID().toString();
		var event = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-learning','unused-synthetic-hash','Synthetic user','UTC','2026-01-01')", owner);
		db.update("INSERT INTO calendar_state (owner_id,revision,time_zone,time_zone_confirmed) VALUES (?,7,'Asia/Shanghai',TRUE)", owner);
		db.update("INSERT INTO calendar_events (id,owner_id,title,kind,starts_at,ends_at,time_zone,version,created_at,updated_at) VALUES (?,?,'Original appointment','COURSE','2026-12-01 08:00:00.123456','2026-12-01 09:00:00.123456','UTC',3,'2026-01-01','2026-01-01')", event, owner);
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IN ('1','2','3') ORDER BY version");
		var original = db.queryForList("SELECT id,owner_id,title,kind,starts_at,ends_at,time_zone,version FROM calendar_events");
		var settings = db.queryForList("SELECT * FROM calendar_state");
		var flyway = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("4").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		assertThat(db.queryForList("SELECT id,owner_id,title,kind,starts_at,ends_at,time_zone,version FROM calendar_events")).isEqualTo(original);
		assertThat(db.queryForList("SELECT * FROM calendar_state")).isEqualTo(settings);
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IN ('1','2','3') ORDER BY version")).isEqualTo(checksums);
		assertThat(db.queryForObject("SELECT learning_task_id FROM calendar_events WHERE id=?", String.class, event)).isNull();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM learning_task_completions", Long.class)).isZero();
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of("target/learning-upgrade-schema.txt"), schema + "\n");
	}

	@Test
	void jobsUpgradePreservesLearningFactsCalendarAndAllAppliedChecksums() throws Exception {
		assertThat(sourceUrl).startsWith("jdbc:mysql://127.0.0.1:").contains("/offerflow_test?").doesNotContain(":33067/");
		var schema = "offerflow_upgrade_jobs_" + UUID.randomUUID().toString().replace("-", "");
		var root = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		root.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replace("/offerflow_test?", "/" + schema + "?");
		Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("4").cleanDisabled(true).load().migrate();
		var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
		var owner = UUID.randomUUID().toString();
		var task = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-jobs','unused-synthetic-hash','Synthetic user','UTC','2026-01-01')", owner);
		db.update("INSERT INTO calendar_state (owner_id,revision,time_zone,time_zone_confirmed) VALUES (?,11,'Asia/Shanghai',TRUE)", owner);
		db.update("INSERT INTO learning_tasks (id,owner_id,title,status,version,created_at,updated_at) VALUES (?,?,'Retained completed task','COMPLETED',3,'2026-01-01','2026-01-02')", task, owner);
		db.update("INSERT INTO learning_task_completions (owner_id,task_id,task_version,actual_minutes,completed_at) VALUES (?,?,3,45,'2026-01-02 01:02:03.123456')", owner, task);
		db.update("INSERT INTO calendar_events (id,owner_id,title,kind,starts_at,ends_at,time_zone,learning_task_id,created_at,updated_at) VALUES (?,?,'Retained preparation','PREPARATION','2026-01-01 08:00:00.123456','2026-01-01 09:00:00.123456','UTC',?,'2026-01-01','2026-01-01')", UUID.randomUUID().toString(), owner, task);
		var original = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : List.of("users", "calendar_state", "learning_tasks", "learning_task_completions", "calendar_events")) {
			original.put(table, db.queryForList("SELECT * FROM " + table));
		}
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IN ('1','2','3','4') ORDER BY version");
		var flyway = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("5").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		original.forEach((table, rows) -> assertThat(db.queryForList("SELECT * FROM " + table)).isEqualTo(rows));
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IN ('1','2','3','4') ORDER BY version")).isEqualTo(checksums);
		for (var table : List.of("job_input_snapshots", "processing_jobs", "job_steps", "outbox_events")) {
			assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)).isZero();
		}
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of("target/jobs-upgrade-schema.txt"), schema + "\n");
	}

	@Test
	void outboxRecoveryUpgradePreservesEveryDispatchStateAttemptLeaseAndAppliedChecksum() throws Exception {
		assertThat(sourceUrl).startsWith("jdbc:mysql://127.0.0.1:").contains("/offerflow_test?").doesNotContain(":33067/");
		var schema = "offerflow_upgrade_outbox_" + UUID.randomUUID().toString().replace("-", "");
		var root = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		root.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replace("/offerflow_test?", "/" + schema + "?");
		Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("5").cleanDisabled(true).load().migrate();
		var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
		var owner = UUID.randomUUID().toString();
		var input = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-outbox','unused-synthetic-hash','Synthetic user','UTC','2026-01-01')", owner);
		db.update("INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at) VALUES (?,?,?,'{}','2026-01-01')", input, owner, "a".repeat(64));
		for (var state : List.of("PENDING", "PUBLISHING", "PUBLISHED", "FAILED")) {
			var job = UUID.randomUUID().toString();
			var step = UUID.randomUUID().toString();
			db.update("""
				INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,version,request_id,created_at,updated_at)
				VALUES (?,?,?,'v1',?,1,?,'QUEUED',3,?,'2026-01-01','2026-01-02')
				""", job, owner, "upgrade_" + state.toLowerCase(java.util.Locale.ROOT), input, "b".repeat(64), UUID.randomUUID().toString());
			db.update("""
				INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,max_attempts,next_attempt_at,created_at,updated_at)
				VALUES (?,?,?,0,'probe','QUEUED',2,'2026-01-02','2026-01-01','2026-01-02')
				""", step, owner, job);
			var publishing = state.equals("PUBLISHING");
			var due = publishing || state.equals("PENDING") ? "2026-01-02 01:02:03.123456" : null;
			db.update("""
				INSERT INTO outbox_events (id,owner_id,job_id,step_id,attempt,state,publish_attempts,generation,publisher_id,lease_until,available_at,last_error,created_at,updated_at)
				VALUES (?,?,?,?,1,?,?,?,?,?,?,?,'2026-01-01','2026-01-02')
				""", UUID.randomUUID().toString(), owner, job, step, state, state.equals("FAILED") ? 8 : 3, 5,
				publishing ? UUID.randomUUID().toString() : null, publishing ? due : null, due, state.equals("PUBLISHED") ? null : "UNKNOWN");
		}
		var original = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : List.of("users", "job_input_snapshots", "processing_jobs", "job_steps")) {
			original.put(table, db.queryForList("SELECT * FROM " + table + " ORDER BY id"));
		}
		var columns = "id,owner_id,job_id,step_id,attempt,state,publish_attempts,generation,publisher_id,lease_until,available_at,last_error,created_at,updated_at";
		var events = db.queryForList("SELECT " + columns + " FROM outbox_events ORDER BY id");
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IN ('1','2','3','4','5') ORDER BY version");
		var flyway = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("6").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		original.forEach((table, rows) -> assertThat(db.queryForList("SELECT * FROM " + table + " ORDER BY id")).isEqualTo(rows));
		assertThat(db.queryForList("SELECT " + columns + " FROM outbox_events ORDER BY id")).isEqualTo(events);
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IN ('1','2','3','4','5') ORDER BY version")).isEqualTo(checksums);
		assertThat(db.queryForList("SELECT publish_limit FROM outbox_events ORDER BY id", Integer.class)).containsExactly(8, 8, 8, 8);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_recoveries", Long.class)).isZero();
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		Files.writeString(Path.of("target/outbox-recovery-upgrade-schema.txt"), schema + "\n");
	}

	@Test
	void assetUpgradePreservesExistingInterviewsJobBudgetsAndRecoveryHistory() throws Exception {
		assertThat(sourceUrl).startsWith("jdbc:mysql://127.0.0.1:").contains("/offerflow_test?").doesNotContain(":33067/");
		var schema = "offerflow_upgrade_assets_" + UUID.randomUUID().toString().replace("-", "");
		var root = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		root.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		Files.writeString(Path.of("target/asset-upgrade-schema.txt"), schema + "\n");
		var url = sourceUrl.replace("/offerflow_test?", "/" + schema + "?");
		Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("6").cleanDisabled(true).load().migrate();
		var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
		var owner = UUID.randomUUID().toString();
		var application = UUID.randomUUID().toString();
		var input = UUID.randomUUID().toString();
		var job = UUID.randomUUID().toString();
		var step = UUID.randomUUID().toString();
		var event = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-assets','unused-synthetic-hash','Synthetic user','UTC','2026-01-01')", owner);
		db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,version,created_at,updated_at) VALUES (?,?,'Retained company','Retained role','INTERVIEWING',7,'2026-01-01','2026-01-02')", application, owner);
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,version,created_at,updated_at) VALUES (?,?,?,'Retained round','COMPLETED',3,'2026-01-01','2026-01-02')", UUID.randomUUID().toString(), owner, application);
		db.update("INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at) VALUES (?,?,?,'{}','2026-01-01')", input, owner, "a".repeat(64));
		db.update("""
			INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,version,request_id,created_at,updated_at)
			VALUES (?,?,'legacy','v1',?,1,?,'QUEUED',2,?,'2026-01-01','2026-01-02')
			""", job, owner, input, "b".repeat(64), UUID.randomUUID().toString());
		db.update("""
			INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,max_attempts,next_attempt_at,created_at,updated_at)
			VALUES (?,?,?,0,'legacy','QUEUED',3,'2026-01-02','2026-01-01','2026-01-02')
			""", step, owner, job);
		db.update("""
			INSERT INTO outbox_events (id,owner_id,job_id,step_id,attempt,state,publish_attempts,publish_limit,generation,last_error,created_at,updated_at)
			VALUES (?,?,?,?,1,'FAILED',16,16,16,'UNKNOWN','2026-01-01','2026-01-02')
			""", event, owner, job, step);
		db.update("""
			INSERT INTO outbox_recoveries (event_id,owner_id,job_id,publish_limit,previous_publish_attempts,previous_error,job_version,request_id,created_at)
			VALUES (?,?,?,16,8,'UNKNOWN',1,?,'2026-01-02')
			""", event, owner, job, UUID.randomUUID().toString());
		var before = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : List.of("users", "applications", "interviews", "job_input_snapshots", "processing_jobs", "job_steps", "outbox_events", "outbox_recoveries")) {
			before.put(table, db.queryForList("SELECT * FROM " + table + " ORDER BY 1"));
		}
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY version");
		var flyway = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("7").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		before.forEach((table, rows) -> assertThat(db.queryForList("SELECT * FROM " + table + " ORDER BY 1")).isEqualTo(rows));
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version<>'7' AND version IS NOT NULL ORDER BY version")).isEqualTo(checksums);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM assets", Long.class)).isZero();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM asset_runs", Long.class)).isZero();
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		var hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
			.digest(before.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
		root.execute("DROP DATABASE `" + schema + "`");
		Files.writeString(Path.of("target/asset-upgrade-evidence.txt"),
			"source=6\ntarget=7\nretained_tables=8\nunchanged_prior_checksums=6\nsnapshot_sha256=" + hash + "\nowned_schema_removed=true\n");
	}

	@Test
	void reminderUpgradePreservesOriginalsExistingAppointmentsAndAllSevenAppliedMigrations() throws Exception {
		assertThat(sourceUrl).startsWith("jdbc:mysql://127.0.0.1:").contains("/offerflow_test?").doesNotContain(":33067/");
		var schema = "offerflow_upgrade_reminders_" + UUID.randomUUID().toString().replace("-", "");
		var root = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		root.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		Files.writeString(Path.of("target/reminder-upgrade-schema.txt"), schema + "\n");
		var url = sourceUrl.replace("/offerflow_test?", "/" + schema + "?");
		Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("7").cleanDisabled(true).load().migrate();
		var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
		var owner = UUID.randomUUID().toString();
		var application = UUID.randomUUID().toString();
		var interview = UUID.randomUUID().toString();
		var asset = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-reminders','unused-synthetic-hash','Synthetic user','UTC','2026-01-01')", owner);
		db.update("INSERT INTO calendar_state (owner_id,revision,time_zone,time_zone_confirmed) VALUES (?,7,'UTC',FALSE)", owner);
		db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,version,created_at,updated_at) VALUES (?,?,'Retained company','Retained role','INTERVIEWING',7,'2026-01-01','2026-01-02')", application, owner);
		db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,version,created_at,updated_at) VALUES (?,?,?,'Retained round','PLANNED',3,'2026-01-01','2026-01-02')", interview, owner, application);
		db.update("""
			INSERT INTO calendar_events (id,owner_id,title,kind,starts_at,ends_at,time_zone,application_id,interview_id,version,created_at,updated_at)
			VALUES (?,?,'Retained appointment','INTERVIEW','2027-01-01 08:00:00.123456','2027-01-01 09:00:00.123456','UTC',?,?,4,'2026-01-01','2026-01-02')
			""", UUID.randomUUID().toString(), owner, application, interview);
		db.update("""
			INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,kind,expected_bytes,object_key,created_at,updated_at,upload_expires_at)
			VALUES (?,?,?,?,'retained.pdf','PDF',100,?,'2026-01-01','2026-01-01','2026-01-02')
			""", asset, owner, application, interview, "originals/" + owner + "/" + asset);
		var before = new LinkedHashMap<String, List<Map<String, Object>>>();
		var tables = db.queryForList("""
			SELECT TABLE_NAME FROM information_schema.tables
			WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME
			""", String.class);
		for (var table : tables) {
			assertThat(table).matches("[a-z_]+");
			before.put(table, db.queryForList("SELECT * FROM " + table + " ORDER BY 1"));
		}
		var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY version");
		var flyway = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("8").cleanDisabled(true).load();
		assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
		before.forEach((table, rows) -> assertThat(db.queryForList("SELECT * FROM " + table + " ORDER BY 1")).isEqualTo(rows));
		assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version<>'8' AND version IS NOT NULL ORDER BY version")).isEqualTo(checksums);
		for (var table : List.of("interview_reminder_settings", "interview_reminders", "reminder_runs", "notifications")) {
			assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)).isZero();
		}
		assertThat(flyway.migrate().migrationsExecuted).isZero();
		var hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
			.digest(before.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
		root.execute("DROP DATABASE `" + schema + "`");
		Files.writeString(Path.of("target/reminder-upgrade-evidence.txt"), "source=7\ntarget=8\nretained_tables="
			+ tables.size() + "\nunchanged_prior_checksums=7\nsnapshot_sha256=" + hash + "\nowned_schema_removed=true\n");
	}

	@Test
	void quartzUpgradePreservesReminderSettingsDueRowsAndAllEightAppliedChecksums() throws Exception {
		assertThat(sourceUrl).startsWith("jdbc:mysql://127.0.0.1:").contains("/offerflow_test?").doesNotContain(":33067/");
		var schema = "offerflow_upgrade_quartz_" + UUID.randomUUID().toString().replace("-", "");
		var root = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		root.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replace("/offerflow_test?", "/" + schema + "?");
		try {
			Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("8").cleanDisabled(true).load().migrate();
			var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
			var owner = UUID.randomUUID().toString();
			var application = UUID.randomUUID().toString();
			var interview = UUID.randomUUID().toString();
			var event = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-quartz','unused-synthetic-hash','Synthetic user','UTC','2026-01-01')", owner);
			db.update("INSERT INTO calendar_state (owner_id,revision,time_zone,time_zone_confirmed) VALUES (?,7,'UTC',FALSE)", owner);
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,created_at,updated_at) VALUES (?,?,'Retained','Synthetic role','INTERVIEWING','2026-01-01','2026-01-01')", application, owner);
			db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,created_at,updated_at) VALUES (?,?,?,'Retained round','PLANNED','2026-01-01','2026-01-01')", interview, owner, application);
			db.update("""
				INSERT INTO calendar_events (id,owner_id,title,kind,starts_at,ends_at,time_zone,application_id,interview_id,version,created_at,updated_at)
				VALUES (?,?,'Retained appointment','INTERVIEW','2027-01-01 08:00:00.123456','2027-01-01 09:00:00.123456','UTC',?,?,4,'2026-01-01','2026-01-02')
				""", event, owner, application, interview);
			db.update("INSERT INTO interview_reminder_settings (interview_id,owner_id,application_id,one_hour,version,updated_at) VALUES (?,?,?,TRUE,3,'2026-01-02')", interview, owner, application);
			db.update("""
				INSERT INTO interview_reminders (id,owner_id,application_id,interview_id,event_id,event_version,settings_version,
				offset_minutes,starts_at,due_at,state,version,created_at,updated_at)
				VALUES (?,?,?,?,?,4,3,60,'2027-01-01 08:00:00.123456','2027-01-01 07:00:00.123456','PENDING',5,'2026-01-02','2026-01-02')
				""", UUID.randomUUID().toString(), owner, application, interview, event);
			var before = new LinkedHashMap<String, List<Map<String, Object>>>();
			for (var table : db.queryForList("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME", String.class)) {
				assertThat(table).matches("[a-z_]+");
				before.put(table, db.queryForList("SELECT * FROM " + table + " ORDER BY 1"));
			}
			var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY version");
			var flyway = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("9").cleanDisabled(true).load();
			assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
			before.forEach((table, rows) -> assertThat(db.queryForList("SELECT * FROM " + table + " ORDER BY 1")).isEqualTo(rows));
			assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version<>'9' AND version IS NOT NULL ORDER BY version")).isEqualTo(checksums);
			var tables = db.queryForList("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME LIKE 'QRTZ_%'", String.class);
			assertThat(tables).hasSize(11);
			for (var table : tables) {
				assertThat(table).matches("QRTZ_[A-Z_]+");
				assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)).isZero();
			}
			assertThat(flyway.migrate().migrationsExecuted).isZero();
			Files.writeString(Path.of("target/quartz-upgrade-evidence.txt"), "source=8\ntarget=9\nretained_tables="
				+ before.size() + "\nunchanged_prior_checksums=8\nempty_scheduler_tables=11\n");
		} finally { root.execute("DROP DATABASE `" + schema + "`"); }
	}

	private Map<String, List<Map<String, Object>>> snapshot(JdbcTemplate db) {
		var snapshot = new LinkedHashMap<String, List<Map<String, Object>>>();
		for (var table : List.of("users", "applications", "interviews", "jd_snapshots", "resume_versions")) {
			snapshot.put(table, db.queryForList("SELECT * FROM " + table + " ORDER BY id"));
		}
		snapshot.put("application_material_versions", db.queryForList("SELECT * FROM application_material_versions ORDER BY application_id, revision"));
		return snapshot;
	}
}
