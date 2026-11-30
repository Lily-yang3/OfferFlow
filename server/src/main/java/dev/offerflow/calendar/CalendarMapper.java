package dev.offerflow.calendar;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import dev.offerflow.applications.ApplicationModels.InterviewStatus;
import dev.offerflow.learning.LearningModels.TaskLink;
import dev.offerflow.common.PageCursor;
import dev.offerflow.calendar.CalendarModels.*;

@Mapper
public interface CalendarMapper {
	String EVENT_COLUMNS = "id, title, kind, status, starts_at, ends_at, time_zone, application_id, interview_id, deadline_at, notes, version, created_at, updated_at, learning_task_id";
	String WINDOW_COLUMNS = "id, title, starts_at, ends_at, time_zone, status, version, created_at, updated_at";
	String AGENDA_WHERE = """
		 FROM calendar_events WHERE owner_id = #{owner} AND status = 'SCHEDULED'
		AND starts_at &lt; #{end} AND ends_at &gt; #{start}
		<if test="interviewsOnly">AND kind IN ('INTERVIEW', 'EXAM')</if>
		""";

	@Select("<script> SELECT " + EVENT_COLUMNS + AGENDA_WHERE + """
		<if test="cursor != null">
			AND (starts_at &gt; #{cursor.createdAt} OR (starts_at = #{cursor.createdAt} AND id &gt; #{cursor.id}))
		</if>
		ORDER BY starts_at, id LIMIT #{count}
		</script>
		""")
	List<Event> agenda(@Param("owner") UUID owner, @Param("start") Instant start, @Param("end") Instant end,
		@Param("interviewsOnly") boolean interviewsOnly, @Param("cursor") PageCursor cursor, @Param("count") int count);

	@Select("<script> SELECT COUNT(*) " + AGENDA_WHERE + "</script>")
	long agendaCount(@Param("owner") UUID owner, @Param("start") Instant start, @Param("end") Instant end,
		@Param("interviewsOnly") boolean interviewsOnly);

	@Select("""
		SELECT COALESCE(c.revision, 0) AS revision, COALESCE(c.time_zone, u.time_zone) AS time_zone,
		COALESCE(c.time_zone_confirmed, FALSE) AS time_zone_confirmed
		FROM users u LEFT JOIN calendar_state c ON c.owner_id = u.id WHERE u.id = #{owner}
		""")
	Settings settings(UUID owner);

	@Insert("""
		INSERT INTO calendar_state (owner_id, time_zone)
		SELECT id, time_zone FROM users WHERE id = #{owner}
		ON DUPLICATE KEY UPDATE owner_id = #{owner}
		""")
	void ensureState(UUID owner);

	@Select("""
		SELECT revision, time_zone, time_zone_confirmed
		FROM calendar_state WHERE owner_id = #{owner} FOR UPDATE
		""")
	Settings lock(UUID owner);

	@Update("UPDATE calendar_state SET revision = revision + 1 WHERE owner_id = #{owner}")
	int advance(UUID owner);

	@Update("UPDATE calendar_state SET time_zone = #{zone} WHERE owner_id = #{owner}")
	void timeZone(@Param("owner") UUID owner, @Param("zone") String zone);

	@Update("UPDATE calendar_state SET time_zone_confirmed = TRUE WHERE owner_id = #{owner}")
	void confirmZone(UUID owner);

	@Select("SELECT " + EVENT_COLUMNS + " FROM calendar_events WHERE owner_id = #{owner} AND id = #{id}")
	Event event(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + EVENT_COLUMNS + " FROM calendar_events WHERE owner_id = #{owner} AND id = #{id} FOR UPDATE")
	Event eventForUpdate(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + WINDOW_COLUMNS + " FROM availability_windows WHERE owner_id = #{owner} AND id = #{id}")
	Window window(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + WINDOW_COLUMNS + " FROM availability_windows WHERE owner_id = #{owner} AND id = #{id} FOR UPDATE")
	Window windowForUpdate(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + EVENT_COLUMNS + """
		 FROM calendar_events WHERE owner_id = #{owner} AND starts_at < #{end} AND ends_at > #{start}
		ORDER BY starts_at, id LIMIT 501
		""")
	List<Event> events(@Param("owner") UUID owner, @Param("start") Instant start, @Param("end") Instant end);

	@Select("SELECT " + WINDOW_COLUMNS + """
		 FROM availability_windows WHERE owner_id = #{owner} AND status = 'SCHEDULED'
		AND starts_at < #{end} AND ends_at > #{start} ORDER BY starts_at, id LIMIT 501
		""")
	List<Window> windows(@Param("owner") UUID owner, @Param("start") Instant start, @Param("end") Instant end);

	@Select("SELECT " + WINDOW_COLUMNS + """
		 FROM availability_windows WHERE owner_id = #{owner} AND status = 'SCHEDULED'
		AND starts_at < #{end} AND ends_at > #{start} ORDER BY starts_at, id LIMIT 501 FOR UPDATE
		""")
	List<Window> windowsForUpdate(@Param("owner") UUID owner, @Param("start") Instant start, @Param("end") Instant end);

	@Select("SELECT " + EVENT_COLUMNS + """
		 FROM calendar_events WHERE owner_id = #{owner} AND kind = 'PREPARATION' AND status = 'SCHEDULED'
		AND starts_at < #{end} AND ends_at > #{start} ORDER BY starts_at, id LIMIT 501 FOR UPDATE
		""")
	List<Event> preparationsForUpdate(@Param("owner") UUID owner, @Param("start") Instant start, @Param("end") Instant end);

	@Select("""
		SELECT status FROM interviews
		WHERE owner_id = #{owner} AND application_id = #{application} AND id = #{interview} FOR UPDATE
		""")
	InterviewStatus interviewStatus(@Param("owner") UUID owner, @Param("application") UUID application, @Param("interview") UUID interview);

	@Select("""
		<script>
		SELECT id, title, kind, status, starts_at, ends_at, time_zone, application_id, interview_id, deadline_at, notes, version, created_at, updated_at, learning_task_id
		FROM calendar_events WHERE owner_id = #{owner} AND status = 'SCHEDULED'
		AND starts_at &lt; #{end} AND ends_at &gt; #{start}
		<if test="exclude != null">AND id != #{exclude}</if>
		ORDER BY starts_at, id LIMIT 1 FOR UPDATE
		</script>
		""")
	Event conflict(@Param("owner") UUID owner, @Param("start") Instant start, @Param("end") Instant end, @Param("exclude") UUID exclude);

	@Select("SELECT " + EVENT_COLUMNS + """
		 FROM calendar_events WHERE owner_id = #{owner} AND interview_id = #{interview} AND status = 'SCHEDULED' FOR UPDATE
		""")
	Event forInterview(@Param("owner") UUID owner, @Param("interview") UUID interview);

	@Select("SELECT " + EVENT_COLUMNS + """
		 FROM calendar_events WHERE owner_id = #{owner} AND scheduled_task_id = #{task} FOR UPDATE
		""")
	Event forTask(@Param("owner") UUID owner, @Param("task") UUID task);

	@Select("""
		SELECT application_id, status FROM learning_tasks WHERE owner_id = #{owner} AND id = #{task} FOR UPDATE
		""")
	TaskLink taskLink(@Param("owner") UUID owner, @Param("task") UUID task);

	@Insert("""
		INSERT INTO calendar_events (id, owner_id, title, kind, starts_at, ends_at, time_zone,
			application_id, interview_id, deadline_at, notes, created_at, updated_at, learning_task_id)
		VALUES (#{event.id}, #{owner}, #{event.title}, #{event.kind}, #{event.startsAt}, #{event.endsAt}, #{event.timeZone},
			#{event.applicationId}, #{event.interviewId}, #{event.deadlineAt}, #{event.notes}, #{event.createdAt}, #{event.updatedAt}, #{event.learningTaskId})
		""")
	void insertEvent(@Param("owner") UUID owner, @Param("event") Event event);

	@Update("""
		UPDATE calendar_events SET title = #{event.title}, kind = #{event.kind}, starts_at = #{event.startsAt},
		ends_at = #{event.endsAt}, time_zone = #{event.timeZone}, application_id = #{event.applicationId},
		interview_id = #{event.interviewId}, deadline_at = #{event.deadlineAt}, notes = #{event.notes}, learning_task_id = #{event.learningTaskId},
		version = version + 1, updated_at = #{event.updatedAt}
		WHERE owner_id = #{owner} AND id = #{event.id} AND version = #{event.version} AND status = 'SCHEDULED'
		""")
	int editEvent(@Param("owner") UUID owner, @Param("event") Event event);

	@Update("""
		UPDATE calendar_events SET status = 'CANCELLED', version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{version} AND status = 'SCHEDULED'
		""")
	int cancelEvent(@Param("owner") UUID owner, @Param("id") UUID id, @Param("version") long version, @Param("now") Instant now);

	@Insert("""
		INSERT INTO availability_windows (id, owner_id, title, starts_at, ends_at, time_zone, created_at, updated_at)
		VALUES (#{window.id}, #{owner}, #{window.title}, #{window.startsAt}, #{window.endsAt}, #{window.timeZone}, #{window.createdAt}, #{window.updatedAt})
		""")
	void insertWindow(@Param("owner") UUID owner, @Param("window") Window window);

	@Update("""
		UPDATE availability_windows SET title = #{window.title}, starts_at = #{window.startsAt}, ends_at = #{window.endsAt},
		time_zone = #{window.timeZone}, version = version + 1, updated_at = #{window.updatedAt}
		WHERE owner_id = #{owner} AND id = #{window.id} AND version = #{window.version} AND status = 'SCHEDULED'
		""")
	int editWindow(@Param("owner") UUID owner, @Param("window") Window window);

	@Update("""
		UPDATE availability_windows SET status = 'CANCELLED', version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{version} AND status = 'SCHEDULED'
		""")
	int cancelWindow(@Param("owner") UUID owner, @Param("id") UUID id, @Param("version") long version, @Param("now") Instant now);
}
