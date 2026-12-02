package dev.offerflow.reminders;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public final class ReminderMaintenance {
	private final ReminderService reminders;
	public ReminderMaintenance(ReminderService reminders) { this.reminders = reminders; }

	public int scan() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Scan must not hold a batch transaction");
		int changed = 0;
		for (var candidate : reminders.candidates(50)) {
			if (Thread.currentThread().isInterrupted()) break;
			if (reminders.advance(candidate.ownerId(), candidate.id())) changed++;
		}
		return changed;
	}
}
