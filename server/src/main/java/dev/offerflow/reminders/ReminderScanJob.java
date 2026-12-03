package dev.offerflow.reminders;

import java.util.function.BooleanSupplier;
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
	private final BooleanSupplier stopping;
	private Thread executing;
	private volatile boolean interrupted;
	private boolean interruptDelivered;
	public ReminderScanJob(ReminderMaintenance reminders) { this(reminders, () -> false); }
	ReminderScanJob(ReminderMaintenance reminders, BooleanSupplier stopping) {
		this.reminders = reminders;
		this.stopping = stopping;
	}

	@Override public void execute(JobExecutionContext context) throws JobExecutionException {
		synchronized (this) { executing = Thread.currentThread(); }
		try {
			if (interrupted || stopping.getAsBoolean() || Thread.currentThread().isInterrupted()) {
				log.atInfo().addKeyValue("event", "reminder_scan_skipped").addKeyValue("fire_id", context.getFireInstanceId())
					.log("Stopping scheduler did not begin another reminder scan");
				return;
			}
			log.atInfo().addKeyValue("event", "reminder_scan_started").addKeyValue("fire_id", context.getFireInstanceId())
				.addKeyValue("recovering", context.isRecovering()).log("Starting bounded persistent reminder scan");
			int changed = reminders.scan();
			log.atInfo().addKeyValue("event", "reminder_scan_completed").addKeyValue("fire_id", context.getFireInstanceId())
				.addKeyValue("changed", changed).log("Reminder scan committed its eligible per-record transitions");
		} catch (RuntimeException failure) {
			log.atError().addKeyValue("event", "reminder_scan_failed").addKeyValue("fire_id", context.getFireInstanceId())
				.addKeyValue("error_type", failure.getClass().getSimpleName())
				.log("Scan stopped; durable records remain available for the next scheduled check");
			throw new JobExecutionException("Reminder scan failed; inspect its structured failure event", false);
		} finally {
			synchronized (this) {
				executing = null;
				// Do not return this job's delivered cancellation signal to Quartz's idle worker.
				if (interruptDelivered) {
					Thread.interrupted();
					interruptDelivered = false;
				}
			}
		}
	}

	@Override public synchronized void interrupt() {
		interrupted = true;
		if (executing != null && !executing.isInterrupted()) {
			interruptDelivered = true;
			executing.interrupt();
		}
	}
}
