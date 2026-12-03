package dev.offerflow.reminders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.common.PageCursor;
import dev.offerflow.reminders.ReminderModels.*;

@Mapper
public interface ReminderMapper {
	String COLUMNS = "id, owner_id, application_id, interview_id, event_id, event_version, settings_version, offset_minutes, starts_at, due_at, state, generation, version, job_id, problem, generated_at";
	String NOTICE = """
		SELECT n.id, n.application_id, n.interview_id, n.event_id, n.company_name, n.round_name, n.event_title,
		n.starts_at, n.due_at, n.offset_minutes, n.created_at, n.read_at,
		CASE WHEN e.status = 'CANCELLED' OR i.status = 'CANCELLED' OR t.status = 'CANCELLED' THEN 'CANCELLED'
		     WHEN i.status = 'COMPLETED' OR t.status = 'COMPLETED' THEN 'COMPLETED'
		     WHEN e.version != n.event_version OR e.interview_id != n.interview_id
		          OR (e.interview_id IS NULL AND n.interview_id IS NOT NULL)
		          OR (n.interview_id IS NULL AND (e.interview_id IS NOT NULL OR e.kind != 'PREPARATION' OR e.learning_task_id IS NULL)) THEN 'UPDATED'
		     WHEN UTC_TIMESTAMP(6) >= n.starts_at THEN 'STARTED' ELSE 'CURRENT' END AS context
		FROM notifications n JOIN calendar_events e ON e.owner_id = n.owner_id AND e.id = n.event_id
		LEFT JOIN interviews i ON i.owner_id = n.owner_id AND i.id = n.interview_id
		LEFT JOIN learning_tasks t ON t.owner_id = e.owner_id AND t.id = e.learning_task_id
		WHERE n.owner_id = #{owner}
		""";

	@Select("SELECT owner_id, application_id, interview_id, one_hour, one_day, version FROM interview_reminder_settings WHERE owner_id = #{owner} AND interview_id = #{interview}")
	Settings settings(@Param("owner") UUID owner, @Param("interview") UUID interview);

	@Select("""
		SELECT owner_id,application_id,interview_id,reminder_one_hour AS one_hour,reminder_one_day AS one_day,
			reminder_settings_version AS version FROM calendar_events
		WHERE owner_id=#{owner} AND id=#{event} AND kind='PREPARATION' AND learning_task_id IS NOT NULL AND interview_id IS NULL
		""")
	Settings preparationSettings(@Param("owner") UUID owner, @Param("event") UUID event);

	@Update("""
		UPDATE calendar_events SET reminder_one_hour=#{hour},reminder_one_day=#{day},
			reminder_settings_version=reminder_settings_version+1
		WHERE owner_id=#{owner} AND id=#{event} AND kind='PREPARATION' AND learning_task_id IS NOT NULL
			AND interview_id IS NULL AND status='SCHEDULED'
		""")
	int updatePreparationSettings(@Param("owner") UUID owner, @Param("event") UUID event, @Param("hour") boolean hour, @Param("day") boolean day);

	@Insert("""
		INSERT INTO interview_reminder_settings (owner_id, application_id, interview_id, updated_at)
		VALUES (#{owner}, #{application}, #{interview}, #{now})
		ON DUPLICATE KEY UPDATE interview_id = #{interview}
		""")
	void ensureSettings(@Param("owner") UUID owner, @Param("application") UUID application, @Param("interview") UUID interview, @Param("now") Instant now);

	@Update("""
		UPDATE interview_reminder_settings SET one_hour = #{hour}, one_day = #{day}, version = version + 1, updated_at = #{now}
		WHERE owner_id = #{settings.ownerId} AND interview_id = #{settings.interviewId} AND version = #{settings.version}
		""")
	int updateSettings(@Param("settings") Settings settings, @Param("hour") boolean hour, @Param("day") boolean day, @Param("now") Instant now);

	@Select("SELECT " + COLUMNS + " FROM interview_reminders WHERE owner_id = #{owner} AND id = #{id}")
	Row row(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT " + COLUMNS + " FROM interview_reminders WHERE owner_id = #{owner} AND id = #{id} FOR UPDATE")
	Row lock(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT " + COLUMNS + " FROM interview_reminders WHERE owner_id = #{owner} AND event_id = #{event} AND event_version = #{version} ORDER BY offset_minutes DESC")
	List<Row> schedule(@Param("owner") UUID owner, @Param("event") UUID event, @Param("version") long version);

	@Insert("""
		INSERT INTO interview_reminders (id, owner_id, application_id, interview_id, event_id, event_version,
		settings_version, offset_minutes, starts_at, due_at, state, created_at, updated_at)
		VALUES (#{row.id}, #{row.ownerId}, #{row.applicationId}, #{row.interviewId}, #{row.eventId}, #{row.eventVersion},
		#{row.settingsVersion}, #{row.offsetMinutes}, #{row.startsAt}, #{row.dueAt}, #{row.state}, #{now}, #{now})
		""")
	void insert(@Param("row") Row row, @Param("now") Instant now);

	@Update("""
		UPDATE interview_reminders SET state = #{state}, problem = #{problem},
		generated_at = CASE WHEN #{state} = 'GENERATED' THEN #{now} ELSE NULL END,
		version = version + 1, updated_at = #{now}
		WHERE owner_id = #{row.ownerId} AND id = #{row.id} AND version = #{row.version} AND state <> 'GENERATED'
		""")
	int state(@Param("row") Row row, @Param("state") State state, @Param("problem") Problem problem, @Param("now") Instant now);

	@Update("""
		UPDATE interview_reminders SET state = 'PENDING', generation = generation + 1, version = version + 1,
		settings_version = #{settingsVersion}, job_id = NULL, problem = NULL, updated_at = #{now}
		WHERE owner_id = #{row.ownerId} AND id = #{row.id} AND version = #{row.version} AND state <> 'GENERATED'
		""")
	int reset(@Param("row") Row row, @Param("settingsVersion") long settingsVersion, @Param("now") Instant now);

	@Update("""
		UPDATE interview_reminders SET state = 'QUEUED', job_id = #{job}, problem = NULL, version = version + 1, updated_at = #{now}
		WHERE owner_id = #{row.ownerId} AND id = #{row.id} AND version = #{row.version} AND state IN ('PENDING', 'FAILED')
		""")
	int queued(@Param("row") Row row, @Param("job") UUID job, @Param("now") Instant now);

	@Update("""
		UPDATE interview_reminders SET state = 'SUPERSEDED', problem = NULL, version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND event_id = #{event} AND event_version <> #{version} AND state IN ('PENDING', 'QUEUED', 'FAILED', 'DISABLED', 'INACTIVE')
		""")
	void supersede(@Param("owner") UUID owner, @Param("event") UUID event, @Param("version") long version, @Param("now") Instant now);

	@Update("""
		UPDATE interview_reminders SET state = 'INACTIVE', problem = NULL, version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND interview_id = #{interview} AND state IN ('PENDING', 'QUEUED', 'FAILED')
		""")
	void inactive(@Param("owner") UUID owner, @Param("interview") UUID interview, @Param("now") Instant now);

	@Select("""
		SELECT r.owner_id, r.id FROM interview_reminders r
		LEFT JOIN processing_jobs j ON j.owner_id = r.owner_id AND j.id = r.job_id
		LEFT JOIN job_input_snapshots input ON input.owner_id = j.owner_id AND input.id = j.input_snapshot_id
		WHERE (r.state = 'PENDING' AND r.due_at <= UTC_TIMESTAMP(6))
		   OR (r.state = 'QUEUED' AND (
		       r.starts_at <= UTC_TIMESTAMP(6) OR j.state IN ('COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED') OR input.available = FALSE
		       OR EXISTS (SELECT 1 FROM outbox_events o JOIN job_steps s ON s.id = o.step_id
		           WHERE o.job_id = r.job_id AND o.state = 'FAILED' AND o.attempt = s.attempt + 1
		           AND s.state IN ('QUEUED', 'RETRY_WAIT'))))
		   OR (r.state = 'FAILED' AND (r.starts_at <= UTC_TIMESTAMP(6)
		       OR (r.problem = 'DISPATCH_FAILED' AND j.state = 'COMPLETED' AND input.available = TRUE)))
		ORDER BY r.due_at, r.id LIMIT #{limit}
		""")
	List<Candidate> candidates(int limit);

	@Insert("""
		INSERT INTO reminder_runs (id, owner_id, reminder_id, generation, job_id, created_at)
		VALUES (#{run.id}, #{run.ownerId}, #{run.reminderId}, #{run.generation}, #{run.jobId}, #{now})
		""")
	void run(@Param("run") Run run, @Param("now") Instant now);
	@Select("SELECT id, owner_id, reminder_id, generation, job_id FROM reminder_runs WHERE owner_id = #{owner} AND job_id = #{job}")
	Run runByJob(@Param("owner") UUID owner, @Param("job") UUID job);

	@Insert("""
		INSERT INTO notifications (id, owner_id, reminder_id, application_id, interview_id, event_id, event_version,
		company_name, round_name, event_title, starts_at, due_at, offset_minutes, created_at)
		SELECT #{id}, r.owner_id, r.id, r.application_id, r.interview_id, r.event_id, r.event_version,
		a.company_name, COALESCE(i.round_name, 'Preparation'), e.title, r.starts_at, r.due_at, r.offset_minutes, #{now}
		FROM interview_reminders r JOIN calendar_events e ON e.owner_id = r.owner_id AND e.id = r.event_id
		LEFT JOIN interviews i ON i.owner_id = r.owner_id AND i.id = r.interview_id
		JOIN applications a ON a.owner_id = r.owner_id AND a.id = r.application_id
		WHERE r.owner_id = #{row.ownerId} AND r.id = #{row.id} AND r.version = #{row.version}
		AND r.due_at <= UTC_TIMESTAMP(6) AND r.starts_at > UTC_TIMESTAMP(6)
		""")
	int insertNotice(@Param("row") Row row, @Param("id") UUID id, @Param("now") Instant now);

	@Select("<script>" + NOTICE + """
		<if test="unreadOnly">AND n.read_at IS NULL</if>
		<if test="cursor != null">
			AND (n.created_at &lt; #{cursor.createdAt} OR (n.created_at = #{cursor.createdAt} AND n.id &lt; #{cursor.id}))
		</if>
		ORDER BY n.created_at DESC, n.id DESC LIMIT #{limit}
		</script>
		""")
	List<Notice> notices(@Param("owner") UUID owner, @Param("unreadOnly") boolean unreadOnly, @Param("cursor") PageCursor cursor, @Param("limit") int limit);
	@Select(NOTICE + " AND n.id = #{id}")
	Notice notice(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT COUNT(*) FROM notifications WHERE owner_id = #{owner} AND read_at IS NULL")
	long unread(UUID owner);
	@Update("UPDATE notifications SET read_at = GREATEST(created_at, UTC_TIMESTAMP(6)) WHERE owner_id = #{owner} AND id = #{id} AND read_at IS NULL")
	int read(@Param("owner") UUID owner, @Param("id") UUID id);
}
