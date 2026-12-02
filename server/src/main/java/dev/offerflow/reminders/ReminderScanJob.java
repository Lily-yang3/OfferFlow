package dev.offerflow.reminders;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.InterruptableJob;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@DisallowConcurrentExecution
public final class ReminderScanJob implements InterruptableJob {
	private static final Logger log = LoggerFactory.getLogger(ReminderScanJob.class);
	private final ReminderMaintenance reminders;
	private volatile Thread executing;
	public ReminderScanJob(ReminderMaintenance reminders) { this.reminders = reminders; }

	@Override public void execute(JobExecutionContext context) throws JobExecutionException {
		executing = Thread.currentThread();
		log.atInfo().addKeyValue("event", "reminder_scan_started").addKeyValue("fire_id", context.getFireInstanceId())
			.addKeyValue("recovering", context.isRecovering()).log("Starting bounded persistent reminder scan");
		try {
			if (Thread.currentThread().isInterrupted()) return;
			int changed = reminders.scan();
			log.atInfo().addKeyValue("event", "reminder_scan_completed").addKeyValue("fire_id", context.getFireInstanceId())
				.addKeyValue("changed", changed).log("Reminder scan committed its eligible per-record transitions");
		} catch (RuntimeException failure) {
			log.atError().addKeyValue("event", "reminder_scan_failed").addKeyValue("fire_id", context.getFireInstanceId())
				.addKeyValue("error_type", failure.getClass().getSimpleName())
				.log("Scan stopped; durable records remain available for the next scheduled check");
			throw new JobExecutionException("Reminder scan failed; inspect its structured failure event", false);
		} finally { executing = null; }
	}

	@Override public void interrupt() {
		var thread = executing;
		if (thread != null) thread.interrupt();
	}
}
