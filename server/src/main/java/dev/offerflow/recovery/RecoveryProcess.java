package dev.offerflow.recovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.WorkerProcess;

public final class RecoveryProcess {
	private static final Logger log = LoggerFactory.getLogger(RecoveryProcess.class);
	private RecoveryProcess() {}

	public static void run(String[] arguments) {
		if (arguments.length == 0) throw new IllegalArgumentException("An explicit recovery command is required.");
		var command = arguments[0];
		var length = switch (command) {
			case "migrate", "initialize", "status" -> 1;
			case "begin-backup", "abort-backup", "snapshot-objects", "replay", "retry-replay" -> 2;
			case "restore-objects" -> 3;
			case "finish-backup" -> 4;
			case "begin-restore" -> 5;
			default -> throw new IllegalArgumentException("Unknown recovery command.");
		};
		if (arguments.length != length) throw new IllegalArgumentException("Unexpected recovery arguments.");
		var application = new SpringApplication(WorkerProcess.Configuration.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.setBannerMode(Banner.Mode.OFF);
		var storage = Set.of("snapshot-objects", "restore-objects", "replay", "retry-replay").contains(command);
		try (var context = application.run("--offerflow.recovery.command=true", "--spring.main.web-application-type=none",
				"--offerflow.reminders.scheduling-enabled=false", "--spring.datasource.hikari.maximum-pool-size=1",
				"--spring.datasource.hikari.minimum-idle=1", "--spring.sql.init.mode=never",
				"--spring.flyway.enabled=false", "--offerflow.assets.enabled=" + storage)) {
			var admin = context.getBean(RecoveryAdmin.class);
			var journal = context.getBean(RecoveryJournal.class);
			var expected = RecoveryJournal.identifier(System.getenv("OFFERFLOW_RECOVERY_EXPECTED_DATABASE"));
			if (!journal.database().equals(expected)
					|| !journal.journalSchema().equals(System.getenv("OFFERFLOW_RECOVERY_JOURNAL_SCHEMA"))) throw new RecoveryJournal.Blocked();
			if (!command.equals("status")) admin.requireQuiescent();
			var result = switch (command) {
				case "migrate" -> {
					var migration = org.flywaydb.core.Flyway.configure().dataSource(context.getBean(javax.sql.DataSource.class))
						.cleanDisabled(true).load().migrate();
					yield Map.of("database", journal.database(), "schema_initialized", true, "migrations_executed", migration.migrationsExecuted);
				}
				case "initialize" -> admin.initialize();
				case "status" -> journal.state();
				case "begin-backup" -> admin.beginBackup(uuid(arguments[1]));
				case "abort-backup" -> admin.abortBackup(uuid(arguments[1]));
				case "finish-backup" -> admin.finishBackup(uuid(arguments[1]), arguments[2], arguments[3]);
				case "begin-restore" -> admin.beginRestore(uuid(arguments[1]), uuid(arguments[2]), arguments[3], arguments[4]);
				case "snapshot-objects" -> context.getBean(RecoveryObjects.class).snapshot(uuid(arguments[1]));
				case "restore-objects" -> context.getBean(RecoveryObjects.class).restore(uuid(arguments[1]), manifest(arguments[2]));
				case "replay", "retry-replay" -> context.getBean(RecoveryReplay.class).run(uuid(arguments[1]), command.equals("retry-replay"));
				default -> throw new IllegalStateException("Unreachable recovery command.");
			};
			System.out.println("OFFERFLOW_RECOVERY_RESULT " + context.getBean(JsonMapper.class).writeValueAsString(result));
		} catch (IOException | RuntimeException failure) {
			log.atError().addKeyValue("event", "recovery_command_failed").addKeyValue("command", command)
				.addKeyValue("error_type", failure.getClass().getSimpleName())
				.log("The recovery command did not complete; no gate was implicitly reopened.");
			throw new IllegalStateException("Recovery failed. Keep the API and worker stopped; inspect the owned command log and retry explicitly.", failure);
		}
	}

	private static UUID uuid(String value) {
		var parsed = UUID.fromString(value);
		if (!parsed.toString().equals(value)) throw new IllegalArgumentException("A canonical operation UUID is required.");
		return parsed;
	}
	private static byte[] manifest(String value) throws IOException {
		var path = Path.of(value).toAbsolutePath().normalize();
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())
				|| Files.size(path) > 20 * 1024 * 1024) throw new IOException("A bounded regular original manifest is required.");
		return Files.readAllBytes(path);
	}
}
