package dev.offerflow.reminders;

import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import dev.offerflow.jobs.JobWorker;

@Configuration(proxyBeanMethods = false)
@ConditionalOnNotWebApplication
public class ReminderConfiguration {
	@Bean("reminder.prepare")
	JobWorker.Handler reminderProposal(ReminderService reminders) { return reminders::prepare; }

	@Bean
	ReminderScanCancellation reminderScanCancellation() { return new ReminderScanCancellation(); }

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "offerflow.reminders.scheduling-enabled", havingValue = "true", matchIfMissing = true)
	ReminderScheduler reminderScheduler(javax.sql.DataSource dataSource, ReminderMaintenance reminders) {
		return new ReminderScheduler(dataSource, reminders);
	}
}
