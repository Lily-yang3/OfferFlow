package dev.offerflow.parsing;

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
class ParsingMigrationIT {
	@Value("${spring.datasource.url}") String sourceUrl;
	@Value("${spring.datasource.username}") String username;
	@Value("${spring.datasource.password}") String password;

	@Test void v10PreservesAllExistingTablesNotificationsOriginalsAndNineMigrationChecksums() throws Exception {
		assertThat(sourceUrl).matches("jdbc:mysql://127\\.0\\.0\\.1:33077/offerflow_upgrade_parsingcore_[a-f0-9]{12}\\?.*");
		var schema = "offerflow_upgrade_parsing_" + UUID.randomUUID().toString().replace("-", "");
		var admin = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, username, password));
		admin.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		var url = sourceUrl.replaceFirst("/offerflow_upgrade_parsingcore_[a-f0-9]{12}\\?", "/" + schema + "?");
		try {
			Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("9").cleanDisabled(true).load().migrate();
			var db = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
			var owner = UUID.randomUUID().toString();
			var application = UUID.randomUUID().toString();
			var interview = UUID.randomUUID().toString();
			var event = UUID.randomUUID().toString();
			var reminder = UUID.randomUUID().toString();
			db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,'legacy-parsing','unused-synthetic-hash','Synthetic user','America/New_York','2026-01-01')", owner);
			db.update("INSERT INTO calendar_state (owner_id,revision,time_zone,time_zone_confirmed) VALUES (?,7,'America/New_York',TRUE)", owner);
			db.update("INSERT INTO applications (id,owner_id,company_name,job_title,stage,version,created_at,updated_at) VALUES (?,?,'Retained','Synthetic role','INTERVIEWING',3,'2026-01-01','2026-01-02')", application, owner);
			db.update("INSERT INTO interviews (id,owner_id,application_id,round_name,status,version,created_at,updated_at) VALUES (?,?,?,'Retained round','PLANNED',2,'2026-01-01','2026-01-02')", interview, owner, application);
			db.update("""
				INSERT INTO calendar_events (id,owner_id,title,kind,starts_at,ends_at,time_zone,application_id,interview_id,version,created_at,updated_at)
				VALUES (?,?,'Retained appointment','INTERVIEW','2027-01-01 08:00:00.123456','2027-01-01 09:00:00.123456','UTC',?,?,4,'2026-01-01','2026-01-02')
				""", event, owner, application, interview);
			db.update("INSERT INTO interview_reminder_settings (interview_id,owner_id,application_id,one_hour,version,updated_at) VALUES (?,?,?,TRUE,3,'2026-01-02')", interview, owner, application);
			db.update("""
				INSERT INTO interview_reminders (id,owner_id,application_id,interview_id,event_id,event_version,settings_version,
				offset_minutes,starts_at,due_at,state,version,created_at,updated_at)
				VALUES (?,?,?,?,?,4,3,60,'2027-01-01 08:00:00.123456','2027-01-01 07:00:00.123456','EXPIRED',5,'2026-01-02','2026-01-02')
				""", reminder, owner, application, interview, event);
			db.update("""
				INSERT INTO notifications (id,owner_id,reminder_id,application_id,interview_id,event_id,event_version,
				company_name,round_name,event_title,starts_at,due_at,offset_minutes,created_at,read_at)
				VALUES (?,?,?,?,?,?,4,'Retained','Retained round','Retained appointment','2027-01-01 08:00:00.123456',
				'2027-01-01 07:00:00.123456',60,'2027-01-01 07:01:00','2027-01-01 07:02:00')
				""", UUID.randomUUID().toString(), owner, reminder, application, interview, event);
			db.update("""
				INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,declared_content_type,kind,expected_bytes,
				object_key,upload_state,version,created_at,updated_at,upload_expires_at)
				VALUES (?,?,?,?,'retained.pdf','application/pdf','PDF',100,?,'WAITING',3,'2026-01-01','2026-01-02','2027-01-01')
				""", UUID.randomUUID().toString(), owner, application, interview, "synthetic/" + UUID.randomUUID());
			var before = new LinkedHashMap<String, List<Map<String, Object>>>();
			for (var table : db.queryForList("""
					SELECT TABLE_NAME FROM information_schema.tables
					WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME
					""", String.class)) {
				assertThat(table).matches("[a-zA-Z_]+");
				before.put(table, db.queryForList("SELECT * FROM `" + table + "` ORDER BY 1"));
			}
			var checksums = db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank");
			assertThat(checksums).hasSize(9);
			var upgraded = Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration").target("10").cleanDisabled(true).load();
			assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
			before.forEach((table, rows) -> assertThat(db.queryForList("SELECT * FROM `" + table + "` ORDER BY 1")).isEqualTo(rows));
			assertThat(db.queryForList("SELECT version,checksum FROM flyway_schema_history WHERE version<>'10' AND version IS NOT NULL ORDER BY installed_rank")).isEqualTo(checksums);
			for (var table : List.of("material_parses", "usage_budgets", "usage_reservations")) {
				assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).isZero();
			}
			assertThat(upgraded.migrate().migrationsExecuted).isZero();
			var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(before.toString().getBytes(StandardCharsets.UTF_8)));
			Files.writeString(Path.of("target/parsing-upgrade-evidence.txt"), "source=9\ntarget=10\nretained_tables="
				+ before.size() + "\nretained_rows=" + before.values().stream().mapToInt(List::size).sum()
				+ "\nunchanged_prior_checksums=9\nnew_empty_tables=3\nsnapshot_sha256=" + digest + "\n");
		} finally { admin.execute("DROP DATABASE `" + schema + "`"); }
	}
}
