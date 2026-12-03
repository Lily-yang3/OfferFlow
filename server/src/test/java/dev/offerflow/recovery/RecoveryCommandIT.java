package dev.offerflow.recovery;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class RecoveryCommandIT {
	private final String url = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_URL"));
	private final String database = Objects.requireNonNull(System.getenv("OFFERFLOW_RECOVERY_EXPECTED_DATABASE"));
	private final String manager = Objects.requireNonNull(System.getenv("OFFERFLOW_RECOVERY_ADMIN_USER"));
	private final String managerPassword = Objects.requireNonNull(System.getenv("OFFERFLOW_RECOVERY_ADMIN_PASSWORD"));
	private final String app = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_USER"));
	private final String appPassword = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_PASSWORD"));
	private final DriverManagerDataSource administration = new DriverManagerDataSource(url, manager, managerPassword);
	private final JdbcTemplate db = new JdbcTemplate(administration);
	private final JsonMapper json = JsonMapper.builder().build();

	private record Snapshot(Map<String, Map<String, Object>> tables, List<Map<String, Object>> history, List<Map<String, Object>> users) {}
	private Snapshot snapshot() {
		var tables = new LinkedHashMap<String, Map<String, Object>>();
		for (var table : db.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() ORDER BY table_name", String.class)) {
			assertThat(table).matches("[A-Za-z][A-Za-z0-9_]{0,63}");
			tables.put(table, db.queryForMap("SHOW CREATE TABLE `" + table + "`"));
		}
		return new Snapshot(tables, db.queryForList(
			"SELECT installed_rank,version,description,type,script,checksum,installed_by,CAST(installed_on AS CHAR) AS installed_on,execution_time,success FROM flyway_schema_history ORDER BY installed_rank"),
			db.queryForList("SELECT id,username,password_hash,display_name,time_zone,CAST(created_at AS CHAR) AS created_at FROM users ORDER BY id"));
	}

	@Test
	void migrationPermissionAndCrossAccountQuiescenceAreCheckedBeforeAnyDdl() throws Exception {
		assertThat(database).matches("offerflow_recovery_migration_[a-f0-9]{12}");
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(database);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()", Long.class)).isZero();
		var directory = Path.of(Objects.requireNonNull(System.getenv("OFFERFLOW_RECOVERY_EVIDENCE_DIR"))).toRealPath();
		assertThat(directory.toString()).contains("/.cache/verification/recovery-");
		Flyway.configure().dataSource(administration).target("15").cleanDisabled(true).load().migrate();
		var owner = UUID.randomUUID().toString();
		db.update("INSERT INTO users (id,username,password_hash,display_name,time_zone,created_at) VALUES (?,?,?,'Synthetic pre-migration user','UTC',UTC_TIMESTAMP(6))",
			owner, "recovery-" + owner.replace("-", ""), "!not-an-authenticating-hash");
		var before = snapshot();
		write(directory, "migration-before.json", before);
		assertThat(run(directory, "no-process", app, appPassword)).isNotZero();
		assertThat(Files.readString(directory.resolve("no-process.log"))).contains("direct global PROCESS grant");
		var rejectedPermission = snapshot();
		write(directory, "migration-after-no-process.json", rejectedPermission);
		assertThat(rejectedPermission).isEqualTo(before);

		try (var other = new DriverManagerDataSource(url, app, appPassword).getConnection()) {
			assertThat(other.getMetaData().getUserName()).doesNotStartWith(manager + "@");
			assertThat(run(directory, "other-account-connected", manager, managerPassword)).isNotZero();
			assertThat(Files.readString(directory.resolve("other-account-connected.log"))).contains("other clients before a recovery command");
			var rejectedClient = snapshot();
			write(directory, "migration-after-other-account.json", rejectedClient);
			assertThat(rejectedClient).isEqualTo(before);
		}
		assertThat(run(directory, "fully-quiescent", manager, managerPassword)).isZero();
		var after = snapshot();
		write(directory, "migration-after-accepted.json", after);
		assertThat(after.users()).isEqualTo(before.users());
		assertThat(db.queryForObject("SELECT COUNT(*) FROM recovery_binding WHERE singleton_id=1 AND instance_id IS NULL AND applied_sequence=0 AND generation=0", Integer.class)).isEqualTo(1);
		assertThat(db.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE version='16' AND success=1", Integer.class)).isEqualTo(1);
		assertThat(after.tables()).hasSize(before.tables().size() + 1).containsAllEntriesOf(before.tables());
		assertThat(after.tables()).containsKey("recovery_binding");
	}

	private int run(Path directory, String label, String user, String password) throws Exception {
		var log = directory.resolve(label + ".log");
		var args = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
			"-cp", System.getProperty("java.class.path"), "dev.offerflow.OfferFlowApplication", "--recovery", "migrate"));
		var builder = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log.toFile());
		var environment = builder.environment();
		environment.keySet().removeIf(key -> key.startsWith("SPRING_") || key.startsWith("OFFERFLOW_RABBIT_"));
		environment.put("OFFERFLOW_DB_USER", user);
		environment.put("OFFERFLOW_DB_PASSWORD", password);
		environment.put("OFFERFLOW_RECOVERY_EXPECTED_DATABASE", database);
		var process = builder.start();
		try {
			if (!process.waitFor(40, TimeUnit.SECONDS)) throw new AssertionError("Bounded migration command did not stop");
			return process.exitValue();
		} finally {
			if (process.isAlive()) {
				process.destroy();
				if (!process.waitFor(10, TimeUnit.SECONDS)) {
					process.destroyForcibly();
					assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
				}
			}
			Files.setPosixFilePermissions(log, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
		}
	}
	private void write(Path directory, String name, Object value) throws Exception {
		Files.writeString(directory.resolve(name), json.writeValueAsString(value), StandardOpenOption.CREATE_NEW);
		Files.setPosixFilePermissions(directory.resolve(name), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
	}
}
