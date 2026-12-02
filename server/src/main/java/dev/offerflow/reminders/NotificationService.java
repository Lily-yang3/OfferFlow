package dev.offerflow.reminders;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import dev.offerflow.common.AppException;
import dev.offerflow.common.ListQuery;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.common.PageCursor;
import dev.offerflow.jobs.JobMapper;
import dev.offerflow.reminders.ReminderModels.*;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class NotificationService {
	private final ReminderMapper mapper;
	private final JobMapper clock;
	public NotificationService(ReminderMapper mapper, JobMapper clock) { this.mapper = mapper; this.clock = clock; }

	@Transactional(readOnly = true)
	public Page<Notice> list(UUID owner, boolean unreadOnly, String cursor, int limit) {
		return ListQuery.page(mapper.notices(owner, unreadOnly, PageCursor.decode(cursor), limit + 1), limit,
			row -> new PageCursor(row.createdAt(), row.id()));
	}

	@Transactional(readOnly = true)
	public Unread unread(UUID owner) { return new Unread(mapper.unread(owner), clock.now()); }

	public Notice read(UUID owner, UUID id) {
		mapper.read(owner, id);
		var notice = mapper.notice(owner, id);
		if (notice == null) throw AppException.notFound();
		return notice;
	}
}
