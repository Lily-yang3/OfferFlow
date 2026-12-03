package dev.offerflow.reminders;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import dev.offerflow.applications.ApplicationMapper;
import dev.offerflow.applications.ApplicationModels.InterviewStatus;
import dev.offerflow.calendar.CalendarMapper;
import dev.offerflow.calendar.CalendarModels;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.learning.LearningModels.TaskStatus;
import dev.offerflow.reminders.ReminderModels.*;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class ReminderSchedule {
	private final ReminderMapper reminders;
	private final CalendarMapper calendar;
	private final ApplicationMapper applications;
	private final JobMapper jobs;
	public ReminderSchedule(ReminderMapper reminders, CalendarMapper calendar, ApplicationMapper applications, JobMapper jobs) {
		this.reminders = reminders; this.calendar = calendar; this.applications = applications; this.jobs = jobs;
	}

	// Callers already hold calendar_state through the enclosing calendar/settings write.
	public void changed(UUID owner, CalendarModels.Event event) {
		var now = jobs.now();
		reminders.supersede(owner, event.id(), event.version(), now);
		if (event.status() != CalendarModels.Status.SCHEDULED) return;
		var settings = event.interviewId() == null ? reminders.preparationSettings(owner, event.id()) : reminders.settings(owner, event.interviewId());
		if (settings == null) return;
		boolean active;
		if (event.interviewId() != null) {
			var interview = applications.findInterview(owner, event.applicationId(), event.interviewId());
			if (interview == null) throw new IllegalStateException("Scheduled interview association is missing");
			active = interview.status() == InterviewStatus.PLANNED;
		} else {
			var task = calendar.taskLink(owner, event.learningTaskId());
			if (task == null) throw new IllegalStateException("Scheduled preparation task is missing");
			active = task.status() == TaskStatus.PENDING || task.status() == TaskStatus.IN_PROGRESS;
		}
		var existing = reminders.schedule(owner, event.id(), event.version());
		for (var minutes : List.of(1440, 60)) {
			var row = existing.stream().filter(value -> value.offsetMinutes() == minutes).findFirst().orElse(null);
			if (row != null && row.state() == State.GENERATED) continue;
			var enabled = settings.includes(minutes) && active;
			if (!enabled) {
				var inactive = active ? State.DISABLED : State.INACTIVE;
				if (row != null && row.state() != inactive) {
					changed(reminders.state(row, inactive, null, now));
				}
			} else if (row == null) {
				reminders.insert(new Row(UUID.randomUUID(), owner, event.applicationId(), event.interviewId(), event.id(),
					event.version(), settings.version(), minutes, event.startsAt(), ReminderRules.due(event.startsAt(), minutes),
					event.startsAt().isAfter(now) ? State.PENDING : State.EXPIRED, 0, 0, null, null, null), now);
			} else if (row.settingsVersion() != settings.version() || row.state() == State.INACTIVE) {
				changed(reminders.reset(row, settings.version(), now));
			}
		}
	}

	public void interviewChanged(UUID owner, UUID interview) {
		var event = calendar.forInterview(owner, interview);
		if (event == null) reminders.inactive(owner, interview, jobs.now());
		else changed(owner, event);
	}

	private static void changed(int count) {
		if (count != 1) throw new IllegalStateException("Reminder eligibility changed while calendar_state was locked");
	}
}
