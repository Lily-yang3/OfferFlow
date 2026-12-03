package dev.offerflow.reminders;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real Quartz JDBC lifecycle with a test-only post-commit barrier and synthetic bounded scan work. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(30)
class ReminderSchedulerIT {
	private final JsonMapper json = JsonMapper.builder().build();
	private final Logger quartzLog = (Logger) LoggerFactory.getLogger("org.quartz");
	private final Logger schedulerLog = (Logger) LoggerFactory.getLogger(ReminderScheduler.class);
	private String sourceUrl, password, baseSchema, schema;
	private JdbcTemplate admin, db;
	private DataSource dataSource;
	private Path evidence, caseFile;
	private ReminderScheduler scheduler;
	private ReminderMaintenance maintenance;
	private AcquisitionGate gate;
	private Thread schedulerThread;
	private LogCapture logs;
	private Map<String, Object> result;
	private boolean created;

	@BeforeAll void boundaries() throws Exception {
		sourceUrl = System.getenv("OFFERFLOW_TEST_DB_URL");
		assertThat(sourceUrl).matches("jdbc:mysql://127\\.0\\.0\\.1:33077/offerflow_upgrade_t29_[a-f0-9]{12}\\?.*");
		password = Objects.requireNonNull(System.getenv("OFFERFLOW_DB_PASSWORD"), "OFFERFLOW_DB_PASSWORD is required");
		baseSchema = sourceUrl.substring(sourceUrl.lastIndexOf('/') + 1, sourceUrl.indexOf('?'));
		admin = new JdbcTemplate(new DriverManagerDataSource(sourceUrl, "offerflow", password));
		assertThat(admin.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(baseSchema);
		assertThat(admin.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE()", Integer.class)).isZero();
		evidence = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "reminder-shutdown-evidence-");
		Files.writeString(Path.of("target/reminder-shutdown-evidence-dir.txt"), evidence.toString());
	}

	@BeforeEach void prepare(TestInfo info) throws Exception {
		created = false;
		gate = null;
		scheduler = null;
		schedulerThread = null;
		logs = null;
		schema = baseSchema + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		result = new LinkedHashMap<>();
		result.put("schema", schema);
		result.put("base_schema", baseSchema);
		result.put("infrastructure", "real MySQL and production Quartz JobStoreTX; test-only scan and post-commit gate");
		caseFile = evidence.resolve(info.getTestMethod().orElseThrow().getName() + ".json");
		Files.writeString(caseFile, json.writeValueAsString(result));
		admin.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
		created = true;
		result.put("owned_schema_created", true);
		Files.writeString(caseFile, json.writeValueAsString(result));
		var url = sourceUrl.replace("/" + baseSchema + "?", "/" + schema + "?");
		dataSource = new DriverManagerDataSource(url, "offerflow", password);
		Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
		db = new JdbcTemplate(dataSource);
		maintenance = mock(ReminderMaintenance.class);
		logs = new LogCapture();
		logs.setContext(quartzLog.getLoggerContext());
		logs.start();
		quartzLog.addAppender(logs);
		schedulerLog.addAppender(logs);
	}

	@AfterEach void cleanup() throws Exception {
		if (!created) return;
		try {
			if (gate != null) gate.release.countDown();
			if (scheduler != null) scheduler.close();
			if (schedulerThread != null) {
				schedulerThread.join(3000);
				assertThat(schedulerThread.isAlive()).as("The owned Quartz scheduling thread must finish before schema cleanup").isFalse();
			}
			until(() -> !shutdownThreadRunning(), Duration.ofSeconds(3));
			if (logs != null) {
				result.put("logs", logs.events.stream().map(event -> Map.of(
					"logger", event.getLoggerName(), "level", event.getLevel().toString(),
					"message", event.getFormattedMessage(), "event", eventName(event))).toList());
				result.put("quartz_errors", logs.events.stream()
					.filter(event -> event.getLoggerName().startsWith("org.quartz") && event.getLevel().isGreaterOrEqual(Level.ERROR)).count());
			}
		} finally {
			if (logs != null) {
				quartzLog.detachAppender(logs);
				schedulerLog.detachAppender(logs);
				logs.stop();
			}
			if (result != null) Files.writeString(caseFile, json.writeValueAsString(result));
		}
		admin.execute("DROP DATABASE `" + schema + "`");
		result.put("owned_schema_removed", true);
		Files.writeString(caseFile, json.writeValueAsString(result));
	}

	@Test void shutdownJoinsAnAcquisitionBeforeClosingItsStore() throws Exception {
		gate = new AcquisitionGate(dataSource);
		start(gate);
		assertThat(gate.entered.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(db.queryForObject("SELECT TRIGGER_STATE FROM QRTZ_TRIGGERS", String.class)).isEqualTo("ACQUIRED");
		try (var caller = Executors.newSingleThreadExecutor()) {
			var stopped = caller.submit(scheduler::close);
			try {
				until(() -> stopped.isDone() || waitingForSchedulerThread(), Duration.ofSeconds(3));
				result.put("close_returned_with_acquisition_held", stopped.isDone());
				result.put("waiting_for_scheduler_thread", waitingForSchedulerThread());
				assertThat(stopped.isDone()).as("Closing must join the acquisition thread, not close JobStore underneath it").isFalse();
				assertThat(waitingForSchedulerThread()).isTrue();
			} finally {
				gate.release.countDown();
				stopped.get(6, TimeUnit.SECONDS);
				schedulerThread.join(3000);
			}
		}
		assertThat(schedulerThread.isAlive()).isFalse();
		result.put("retained_triggers", db.queryForList("SELECT TRIGGER_STATE,NEXT_FIRE_TIME FROM QRTZ_TRIGGERS"));
		result.put("retained_acquisitions", db.queryForList("SELECT STATE,INSTANCE_NAME FROM QRTZ_FIRED_TRIGGERS"));
		verifyNoInteractions(maintenance);
		assertHealthyStop();
	}

	@Test void stoppingWhileWaitingForTheNextFutureTriggerDoesNotLogAShutDownStoreError() throws Exception {
		start(dataSource);
		until(() -> db.queryForObject("""
			SELECT COUNT(*) FROM QRTZ_TRIGGERS
			WHERE TRIGGER_STATE='ACQUIRED' AND NEXT_FIRE_TIME>UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000
			""", Integer.class) == 1, Duration.ofSeconds(5));
		result.put("future_trigger_acquired_before_stop", true);
		scheduler.close();
		schedulerThread.join(3000);
		assertThat(schedulerThread.isAlive()).isFalse();
		verify(maintenance).scan();
		verifyNoMoreInteractions(maintenance);
		assertHealthyStop();
		result.put("retained_triggers", db.queryForList("SELECT TRIGGER_STATE,NEXT_FIRE_TIME FROM QRTZ_TRIGGERS"));
	}

	@Test void aBusySingleWorkerIsInterruptedBeforeWaitingForTheSchedulerThread() throws Exception {
		var started = new CountDownLatch(1);
		var interrupted = new CountDownLatch(1);
		when(maintenance.scan()).thenAnswer(call -> {
			started.countDown();
			try { new CountDownLatch(1).await(10, TimeUnit.SECONDS); }
			catch (InterruptedException stopping) { Thread.currentThread().interrupt(); interrupted.countDown(); }
			return 0;
		});
		start(dataSource);
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		until(() -> Arrays.stream(schedulerThread.getStackTrace()).anyMatch(frame ->
			frame.getClassName().equals("org.quartz.simpl.SimpleThreadPool") && frame.getMethodName().equals("blockForAvailableThreads")),
			Duration.ofSeconds(3));
		long before = System.nanoTime();
		scheduler.close();
		long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
		result.put("elapsed_ms", elapsed);
		result.put("scan_interrupted", interrupted.getCount() == 0);
		assertThat(interrupted.getCount()).isZero();
		assertThat(elapsed).isLessThan(4000);
		assertThat(schedulerThread.isAlive()).isFalse();
		verify(maintenance).scan();
		verifyNoMoreInteractions(maintenance);
		assertHealthyStop();
	}

	@Test void aBlockedAcquisitionReturnsAtTheBoundAndReportsTimeoutInsteadOfGracefulCompletion() throws Exception {
		gate = new AcquisitionGate(dataSource);
		start(gate);
		assertThat(gate.entered.await(5, TimeUnit.SECONDS)).isTrue();
		long before = System.nanoTime();
		try {
			scheduler.close();
			long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
			result.put("elapsed_ms", elapsed);
			result.put("acquisition_still_held_at_return", gate.release.getCount() == 1);
			assertThat(elapsed).isBetween(4500L, 8000L);
			assertThat(gate.release.getCount()).isEqualTo(1);
			assertThat(logs.events.stream().map(ReminderSchedulerIT::eventName).toList())
				.contains("reminder_scheduler_stop_timeout").doesNotContain("reminder_scheduler_stopped");
			verifyNoInteractions(maintenance);
		} finally {
			gate.release.countDown();
			schedulerThread.join(3000);
			until(() -> !shutdownThreadRunning(), Duration.ofSeconds(3));
		}
	}

	private void start(DataSource source) {
		scheduler = new ReminderScheduler(source, maintenance);
		scheduler.start();
		var threads = Thread.getAllStackTraces().keySet().stream()
			.filter(thread -> thread.getName().equals("OfferFlowReminders_QuartzSchedulerThread")).toList();
		assertThat(threads).hasSize(1);
		schedulerThread = threads.getFirst();
	}

	private void assertHealthyStop() {
		assertThat(logs.events.stream().filter(event -> event.getLevel().isGreaterOrEqual(Level.ERROR)).toList()).isEmpty();
		assertThat(logs.events.stream().map(ReminderSchedulerIT::eventName).toList()).contains("reminder_scheduler_stopped");
	}

	private static boolean waitingForSchedulerThread() {
		return Thread.getAllStackTraces().entrySet().stream()
			.filter(entry -> entry.getKey().getName().equals("offerflow-reminder-shutdown"))
			.anyMatch(entry -> Arrays.stream(entry.getValue()).anyMatch(frame ->
				frame.getClassName().equals("org.quartz.core.QuartzSchedulerThread") && frame.getMethodName().equals("halt")));
	}

	private static boolean shutdownThreadRunning() {
		return Thread.getAllStackTraces().keySet().stream().anyMatch(thread -> thread.getName().equals("offerflow-reminder-shutdown"));
	}

	private static String eventName(ILoggingEvent event) {
		if (event.getKeyValuePairs() == null) return "";
		return event.getKeyValuePairs().stream().filter(pair -> pair.key.equals("event")).map(pair -> String.valueOf(pair.value)).findFirst().orElse("");
	}

	private static void until(BooleanSupplier ready, Duration timeout) throws Exception {
		long end = System.nanoTime() + timeout.toNanos();
		while (!ready.getAsBoolean()) {
			if (System.nanoTime() >= end) throw new AssertionError("Timed out waiting for the owned scheduler lifecycle");
			Thread.sleep(10);
		}
	}

	private static final class LogCapture extends AppenderBase<ILoggingEvent> {
		final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();
		@Override protected void append(ILoggingEvent event) { events.add(event); }
	}

	private static final class AcquisitionGate extends DelegatingDataSource {
		final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
		private final AtomicBoolean held = new AtomicBoolean();
		AcquisitionGate(DataSource delegate) { super(delegate); }
		@Override public Connection getConnection() throws SQLException {
			var connection = super.getConnection();
			return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
				Object value;
				try { value = method.invoke(connection, args); }
				catch (InvocationTargetException failure) { throw failure.getCause(); }
				if (method.getName().equals("commit") && Thread.currentThread().getName().equals("OfferFlowReminders_QuartzSchedulerThread")
						&& held.compareAndSet(false, true)) {
					entered.countDown();
					boolean interrupted = false;
					long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
					try {
						while (release.getCount() > 0) {
							long remaining = end - System.nanoTime();
							if (remaining <= 0) throw new SQLException("Synthetic post-commit barrier was not released");
							try { release.await(remaining, TimeUnit.NANOSECONDS); }
							catch (InterruptedException stopping) { interrupted = true; }
						}
					} finally { if (interrupted) Thread.currentThread().interrupt(); }
				}
				return value;
			});
		}
	}
}
