package dev.offerflow.plans;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import dev.offerflow.calendar.*;
import dev.offerflow.assets.AssetMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.common.RequestHash;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.reminders.ReminderSchedule;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.plans.PlanModels.*;

@Service
@Transactional(propagation = Propagation.MANDATORY)
public class PlanCleanup {
	private final PlanMapper mapper;
	private final CalendarService calendar;
	private final CalendarMapper events;
	private final ReminderSchedule reminders;
	private final JobMapper jobs;
	private final AssetMapper assets;
	private final JsonMapper json;
	public PlanCleanup(PlanMapper mapper, CalendarService calendar, CalendarMapper events, ReminderSchedule reminders, JobMapper jobs,
			AssetMapper assets, JsonMapper json) {
		this.mapper = mapper; this.calendar = calendar; this.events = events; this.reminders = reminders; this.jobs = jobs;
		this.assets = assets; this.json = json;
	}

	// The asset is already locked; this must precede all cleanup job/input locks.
	public void lockForAsset(UUID owner) { calendar.lockForRelatedWrite(owner); }

	public void invalidateForAsset(UUID owner, UUID asset) {
		boolean changedCalendar = false;
		for (var id : mapper.derived(owner, asset)) {
			mapper.lock(owner, id);
			var now = jobs.now();
			mapper.invalidate(owner, id, now);
			mapper.invalidateConfirmations(owner, id, now);
			for (var resource : mapper.resources(owner, id)) {
				if (resource.redactedAt() != null) continue;
				var task = mapper.taskContent(owner, resource.taskId());
				var event = mapper.eventContent(owner, resource.eventId());
				PlanService.changed(mapper.redactTask(owner, resource.taskId(), redact(resource, task), now));
				PlanService.changed(mapper.redactEvent(owner, resource.eventId(), redact(resource, event), now));
				reminders.changed(owner, events.event(owner, resource.eventId()));
				int retainedNotices = 0;
				for (var notice : mapper.noticeContents(owner, resource.eventId())) {
					if (resource.generatedTitleSha256().equals(RequestHash.of(json, notice.title()))) mapper.redactNotice(owner, notice.id());
					else retainedNotices++;
				}
				PlanService.changed(mapper.redacted(resource, edited(resource, task), edited(resource, event), retainedNotices, now));
				changedCalendar = true;
			}
		}
		if (changedCalendar) calendar.advanceForRelatedWrite(owner);
	}

	public void purgeForAsset(UUID owner, UUID asset) {
		invalidateForAsset(owner, asset);
		for (var id : mapper.derived(owner, asset)) mapper.purge(owner, id, jobs.now());
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public DeletionImpact impact(UUID owner, UUID asset) {
		var original = assets.row(owner, asset);
		if (original == null) throw AppException.notFound();
		int tasks = 0, editedTasks = 0, editedEvents = 0, editedNotices = 0;
		long completions = 0;
		boolean purged = true;
		var plans = mapper.derived(owner, asset);
		for (var id : plans) {
			purged &= mapper.row(owner, id).redactedAt() != null;
			for (var resource : mapper.resources(owner, id)) {
				tasks++;
				completions += mapper.completions(owner, resource.taskId());
				if (resource.redactedAt() == null) {
					if (edited(resource, mapper.taskContent(owner, resource.taskId()))) editedTasks++;
					if (edited(resource, mapper.eventContent(owner, resource.eventId()))) editedEvents++;
					editedNotices += (int) mapper.noticeContents(owner, resource.eventId()).stream()
						.filter(notice -> !resource.generatedTitleSha256().equals(RequestHash.of(json, notice.title()))).count();
				} else {
					if (resource.taskEditedContentRetained()) editedTasks++;
					if (resource.eventEditedContentRetained()) editedEvents++;
					editedNotices += resource.notificationEditedContentRetained();
				}
			}
		}
		return new DeletionImpact(plans.size(), tasks, tasks, editedTasks, editedEvents, editedNotices, completions,
			original.deleteRequestedAt() != null, purged,
			List.of("plans", "learning_tasks", "calendar", "reminders", "notifications"),
			"Generated fields are removed by their creation hashes. Later user-edited fields, completion facts and independent manual records remain. "
				+ "Retained edits may still refer to the source; source deletion does not claim that all user-authored text is erased.");
	}

	private Content redact(ResourceRow resource, Content current) {
		return new Content(resource.generatedTitleSha256().equals(RequestHash.of(json, current.title())) ? "Source removed" : current.title(),
			resource.generatedNotesSha256().equals(RequestHash.of(json, current.notes())) ? null : current.notes());
	}
	private boolean edited(ResourceRow resource, Content current) {
		return !resource.generatedTitleSha256().equals(RequestHash.of(json, current.title()))
			|| !resource.generatedNotesSha256().equals(RequestHash.of(json, current.notes()));
	}
}
