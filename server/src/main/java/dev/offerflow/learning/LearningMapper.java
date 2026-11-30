package dev.offerflow.learning;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import dev.offerflow.common.PageCursor;
import dev.offerflow.learning.LearningModels.*;

@Mapper
public interface LearningMapper {
	String QUESTION_COLUMNS = "id, question, original_answer, source, application_id, interview_id, version, created_at, updated_at";
	String TASK_COLUMNS = """
		t.id, t.title, t.notes, t.application_id, t.question_id, t.status, t.version, t.created_at, t.updated_at,
		e.id AS calendar_event_id, e.starts_at AS scheduled_start, e.ends_at AS scheduled_end, e.time_zone AS scheduled_time_zone,
		(SELECT COUNT(*) FROM learning_task_completions c WHERE c.owner_id = t.owner_id AND c.task_id = t.id) AS completion_count,
		(SELECT MAX(c.completed_at) FROM learning_task_completions c WHERE c.owner_id = t.owner_id AND c.task_id = t.id) AS last_completed_at
		""";
	String TASK_FROM = """
		 FROM learning_tasks t LEFT JOIN calendar_events e ON e.owner_id = t.owner_id AND e.scheduled_task_id = t.id
		WHERE t.owner_id = #{owner}
		""";

	@Select("SELECT " + QUESTION_COLUMNS + " FROM learning_questions WHERE owner_id = #{owner} AND id = #{id}")
	Question question(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + QUESTION_COLUMNS + " FROM learning_questions WHERE owner_id = #{owner} AND id = #{id} FOR UPDATE")
	Question questionForUpdate(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("""
		<script>
		SELECT id, question, source, application_id, interview_id, version, created_at, updated_at
		FROM learning_questions WHERE owner_id = #{owner}
		<if test="application != null">AND application_id = #{application}</if>
		<if test="search != null">AND (question LIKE #{search} ESCAPE '!' OR source LIKE #{search} ESCAPE '!')</if>
		<if test="cursor != null">
			AND (created_at &lt; #{cursor.createdAt} OR (created_at = #{cursor.createdAt} AND id &lt; #{cursor.id}))
		</if>
		ORDER BY created_at DESC, id DESC LIMIT #{count}
		</script>
		""")
	List<QuestionSummary> questions(@Param("owner") UUID owner, @Param("application") UUID application,
		@Param("search") String search, @Param("cursor") PageCursor cursor, @Param("count") int count);

	@Insert("""
		INSERT INTO learning_questions (id, owner_id, question, original_answer, source, application_id, interview_id, created_at, updated_at)
		VALUES (#{id}, #{owner}, #{input.question}, #{input.originalAnswer}, #{input.source}, #{input.applicationId}, #{input.interviewId}, #{now}, #{now})
		""")
	void insertQuestion(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") QuestionInput input, @Param("now") Instant now);

	@Update("""
		UPDATE learning_questions SET version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{version}
		""")
	int reserveAnswer(@Param("owner") UUID owner, @Param("id") UUID id, @Param("version") long version, @Param("now") Instant now);

	@Insert("""
		INSERT INTO learning_answer_revisions (id, owner_id, question_id, revision, answer, notes, created_at)
		VALUES (#{id}, #{owner}, #{question}, #{revision}, #{input.answer}, #{input.notes}, #{now})
		""")
	void insertAnswer(@Param("owner") UUID owner, @Param("question") UUID question, @Param("id") UUID id,
		@Param("revision") long revision, @Param("input") AnswerInput input, @Param("now") Instant now);

	@Select("""
		<script>
		SELECT id, revision, answer, notes, created_at FROM learning_answer_revisions
		WHERE owner_id = #{owner} AND question_id = #{question}
		<if test="before != null">AND revision &lt; #{before}</if>
		ORDER BY revision DESC LIMIT #{count}
		</script>
		""")
	List<AnswerRevision> answers(@Param("owner") UUID owner, @Param("question") UUID question,
		@Param("before") Long before, @Param("count") int count);

	@Select("""
		SELECT id, revision, answer, notes, created_at FROM learning_answer_revisions
		WHERE owner_id = #{owner} AND question_id = #{question} AND id = #{id}
		""")
	AnswerRevision answer(@Param("owner") UUID owner, @Param("question") UUID question, @Param("id") UUID id);

	@Select("SELECT " + TASK_COLUMNS + TASK_FROM + " AND t.id = #{id}")
	Task task(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + TASK_COLUMNS + TASK_FROM + " AND t.id = #{id} FOR UPDATE")
	Task taskForUpdate(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("<script> SELECT " + TASK_COLUMNS + TASK_FROM + """
		<if test="filter != null">
			<choose>
				<when test="filter.name() == 'OPEN'">AND t.status IN ('PENDING', 'IN_PROGRESS')</when>
				<otherwise>AND t.status = #{filter}</otherwise>
			</choose>
		</if>
		<if test="application != null">AND t.application_id = #{application}</if>
		<if test="question != null">AND t.question_id = #{question}</if>
		<if test="search != null">AND (t.title LIKE #{search} ESCAPE '!' OR t.notes LIKE #{search} ESCAPE '!')</if>
		<if test="cursor != null">
			AND (t.created_at &lt; #{cursor.createdAt} OR (t.created_at = #{cursor.createdAt} AND t.id &lt; #{cursor.id}))
		</if>
		ORDER BY t.created_at DESC, t.id DESC LIMIT #{count}
		</script>
		""")
	List<Task> tasks(@Param("owner") UUID owner, @Param("filter") TaskFilter filter, @Param("application") UUID application,
		@Param("question") UUID question, @Param("search") String search, @Param("cursor") PageCursor cursor, @Param("count") int count);

	@Insert("""
		INSERT INTO learning_tasks (id, owner_id, title, notes, application_id, question_id, created_at, updated_at)
		VALUES (#{id}, #{owner}, #{input.title}, #{input.notes}, #{input.applicationId}, #{input.questionId}, #{now}, #{now})
		""")
	void insertTask(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") TaskInput input, @Param("now") Instant now);

	@Update("""
		UPDATE learning_tasks SET title = #{input.title}, notes = #{input.notes}, version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{input.version}
		""")
	int editTask(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") EditTask input, @Param("now") Instant now);

	@Update("""
		UPDATE learning_tasks SET status = #{input.status}, version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{input.version}
		""")
	int changeTaskStatus(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") ChangeTaskStatus input, @Param("now") Instant now);

	@Insert("""
		INSERT INTO learning_task_completions (owner_id, task_id, task_version, actual_minutes, notes, completed_at)
		VALUES (#{owner}, #{id}, #{version}, #{input.actualMinutes}, #{input.completionNotes}, #{now})
		""")
	void insertCompletion(@Param("owner") UUID owner, @Param("id") UUID id, @Param("version") long version,
		@Param("input") ChangeTaskStatus input, @Param("now") Instant now);

	@Select("""
		<script>
		SELECT task_version, actual_minutes, notes, completed_at FROM learning_task_completions
		WHERE owner_id = #{owner} AND task_id = #{id}
		<if test="before != null">AND task_version &lt; #{before}</if>
		ORDER BY task_version DESC LIMIT #{count}
		</script>
		""")
	List<Completion> completions(@Param("owner") UUID owner, @Param("id") UUID id, @Param("before") Long before, @Param("count") int count);

	@Select("""
		SELECT task_version, actual_minutes, notes, completed_at FROM learning_task_completions
		WHERE owner_id = #{owner} AND task_id = #{id} ORDER BY task_version DESC LIMIT 1 FOR UPDATE
		""")
	Completion latestCompletionForUpdate(@Param("owner") UUID owner, @Param("id") UUID id);
}
