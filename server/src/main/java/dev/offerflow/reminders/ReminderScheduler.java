package dev.offerflow.reminders;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.quartz.*;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.utils.ConnectionProvider;
import org.quartz.utils.DBConnectionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ReminderScheduler implements AutoCloseable {
	private static final Logger log = LoggerFactory.getLogger(ReminderScheduler.class);
	private static final JobKey JOB = new JobKey("scan", "reminders");
	private static final TriggerKey TRIGGER = new TriggerKey("scan", "reminders");
	private static final int INTERVAL_SECONDS = 10;
	private final DataSource dataSource;
	private final ReminderMaintenance reminders;
	private Scheduler scheduler;
	private final AtomicBoolean closing = new AtomicBoolean();

	public ReminderScheduler(DataSource dataSource, ReminderMaintenance reminders) {
		this.dataSource = dataSource;
		this.reminders = reminders;
	}

	public synchronized void start() {
		if (scheduler != null) throw new IllegalStateException("Reminder scheduler already initialized");
		var instance = UUID.randomUUID().toString();
		var provider = "reminders-" + instance;
		DBConnectionManager.getInstance().addConnectionProvider(provider, new ConnectionProvider() {
			@Override public Connection getConnection() throws SQLException { return dataSource.getConnection(); }
			@Override public void initialize() {}
			// Spring owns the shared pool; Quartz owns only its borrowed connections.
			@Override public void shutdown() {}
		});
		var properties = new Properties();
		properties.setProperty("org.quartz.scheduler.instanceName", "OfferFlowReminders");
		properties.setProperty("org.quartz.scheduler.instanceId", instance);
		properties.setProperty("org.quartz.scheduler.skipUpdateCheck", "true");
		properties.setProperty("org.quartz.scheduler.makeSchedulerThreadDaemon", "true");
		properties.setProperty("org.quartz.scheduler.interruptJobsOnShutdown", "true");
		properties.setProperty("org.quartz.scheduler.interruptJobsOnShutdownWithWait", "true");
		properties.setProperty("org.quartz.threadPool.class", "org.quartz.simpl.SimpleThreadPool");
		properties.setProperty("org.quartz.threadPool.threadCount", "1");
		properties.setProperty("org.quartz.threadPool.makeThreadsDaemons", "true");
		properties.setProperty("org.quartz.jobStore.class", "org.quartz.impl.jdbcjobstore.JobStoreTX");
		properties.setProperty("org.quartz.jobStore.driverDelegateClass", "org.quartz.impl.jdbcjobstore.StdJDBCDelegate");
		properties.setProperty("org.quartz.jobStore.dataSource", provider);
		properties.setProperty("org.quartz.jobStore.tablePrefix", "QRTZ_");
		properties.setProperty("org.quartz.jobStore.useProperties", "true");
		properties.setProperty("org.quartz.jobStore.isClustered", "true");
		properties.setProperty("org.quartz.jobStore.clusterCheckinInterval", "5000");
		properties.setProperty("org.quartz.jobStore.misfireThreshold", "5000");
		try {
			scheduler = new StdSchedulerFactory(properties).getScheduler();
			scheduler.setJobFactory((bundle, ignored) -> {
				if (bundle.getJobDetail().getJobClass() != ReminderScanJob.class) {
					throw new SchedulerException("Unexpected persisted reminder job class");
				}
				return new ReminderScanJob(reminders, closing::get);
			});
			var job = JobBuilder.newJob(ReminderScanJob.class).withIdentity(JOB).storeDurably().requestRecovery().build();
			var trigger = TriggerBuilder.newTrigger().withIdentity(TRIGGER).forJob(JOB).startNow()
				.withSchedule(SimpleScheduleBuilder.simpleSchedule().withIntervalInSeconds(INTERVAL_SECONDS)
					.repeatForever().withMisfireHandlingInstructionNowWithExistingCount()).build();
			try {
				scheduler.scheduleJob(job, trigger);
			} catch (ObjectAlreadyExistsException existing) {
				var savedJob = scheduler.getJobDetail(JOB);
				var savedTrigger = scheduler.getTrigger(TRIGGER);
				if (savedJob == null || savedJob.getJobClass() != ReminderScanJob.class || !savedJob.isDurable()
						|| !savedJob.isConcurrentExecutionDisallowed() || !savedJob.requestsRecovery()
						|| !(savedTrigger instanceof SimpleTrigger simple) || !JOB.equals(simple.getJobKey())
						|| simple.getRepeatInterval() != INTERVAL_SECONDS * 1000L || simple.getRepeatCount() != SimpleTrigger.REPEAT_INDEFINITELY
						|| simple.getMisfireInstruction() != SimpleTrigger.MISFIRE_INSTRUCTION_RESCHEDULE_NOW_WITH_EXISTING_REPEAT_COUNT) {
					throw new SchedulerException("Persisted reminder scan differs from the supported schedule");
				}
			}
			scheduler.start();
			log.atInfo().addKeyValue("event", "reminder_scheduler_ready").addKeyValue("instance_id", instance)
				.addKeyValue("job_store", "JDBC JobStoreTX").addKeyValue("interval_seconds", INTERVAL_SECONDS)
				.log("Persistent reminder scheduling is ready; business reminder rows remain authoritative");
		} catch (SchedulerException failure) {
			log.atError().addKeyValue("event", "reminder_scheduler_failed").addKeyValue("error_type", failure.getClass().getSimpleName())
				.log("Persistent reminder scheduling could not start; no fallback scheduler was installed");
			throw new IllegalStateException("Reminder scheduling could not start", failure);
		}
	}

	@Override public synchronized void close() {
		if (scheduler == null || !closing.compareAndSet(false, true)) return;
		var shutdown = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("offerflow-reminder-shutdown").factory());
		var completion = shutdown.submit(() -> {
			// Quartz joins its scheduling thread before interrupting jobs; free a busy single-worker pool first.
			scheduler.standby();
			scheduler.interrupt(JOB);
			scheduler.shutdown(true);
			return null;
		});
		shutdown.shutdown();
		try {
			completion.get(5, TimeUnit.SECONDS);
			log.atInfo().addKeyValue("event", "reminder_scheduler_stopped")
				.log("Scheduler and in-flight scans stopped; durable records remain available for recovery");
		} catch (TimeoutException failure) {
			completion.cancel(true);
			log.atError().addKeyValue("event", "reminder_scheduler_stop_timeout").addKeyValue("limit_ms", 5000)
				.log("Scheduler teardown did not finish in time; outstanding work is not reported as gracefully completed");
		} catch (InterruptedException interrupted) {
			completion.cancel(true);
			Thread.currentThread().interrupt();
			log.atWarn().addKeyValue("event", "reminder_scheduler_stop_interrupted")
				.log("Scheduler teardown interrupted; durable recovery remains required");
		} catch (ExecutionException failure) {
			log.atError().addKeyValue("event", "reminder_scheduler_stop_failed")
				.addKeyValue("error_type", failure.getCause().getClass().getSimpleName()).log("Scheduler teardown failed");
			throw new IllegalStateException("Reminder scheduler did not shut down cleanly", failure);
		}
	}
}
