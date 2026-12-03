package dev.offerflow.plans;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.common.PageCursor;
import dev.offerflow.plans.PlanModels.*;

@Mapper
public interface PlanMapper {
	String PLAN = """
		id,owner_id,analysis_id,input_id,proposal_action_id,analysis_version,input_sha256,sources_sha256,
		sources_json,calendar_revision,actions_sha256,body_json,revision,state,redacted_at,created_at,updated_at
		""";
	String CONFIRMATION = """
		id,owner_id,plan_id,plan_revision,input_id,input_sha256,sources_sha256,calendar_revision,actions_sha256,
		expires_at,consumed_at,invalidated_at,created_at
		""";
	String SUBMISSION = """
		id,owner_id,plan_id,confirmation_id,request_hash,state,attempt_token,lease_until,result_json,problem,created_at,updated_at
		""";
	@Select("SELECT " + PLAN + " FROM plan_drafts WHERE owner_id=#{owner} AND id=#{id}")
	Row row(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT " + PLAN + " FROM plan_drafts WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
	Row lock(@Param("owner") UUID owner, @Param("id") UUID id);
	@Insert("""
		INSERT INTO plan_drafts (id,owner_id,analysis_id,input_id,proposal_action_id,analysis_version,input_sha256,
			sources_sha256,sources_json,calendar_revision,actions_sha256,body_json,created_at,updated_at)
		VALUES (#{id},#{ownerId},#{analysisId},#{inputId},#{proposalActionId},#{analysisVersion},#{inputSha256},
			#{sourcesSha256},#{sourcesJson},#{calendarRevision},#{actionsSha256},#{bodyJson},#{createdAt},#{updatedAt})
		""")
	void insert(Row row);
	@Update("""
		UPDATE plan_drafts SET body_json=#{body},actions_sha256=#{hash},calendar_revision=#{calendarRevision},
			revision=revision+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND revision=#{row.revision} AND state='DRAFT'
		""")
	int edit(@Param("row") Row row, @Param("body") String body, @Param("hash") String hash,
		@Param("calendarRevision") long calendarRevision, @Param("now") Instant now);
	@Update("""
		UPDATE plan_drafts SET state=#{state},revision=revision+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND revision=#{row.revision} AND state='DRAFT'
		""")
	int state(@Param("row") Row row, @Param("state") State state, @Param("now") Instant now);
	@Select("<script>SELECT " + PLAN + """
		 FROM plan_drafts p WHERE p.owner_id=#{owner} AND p.analysis_id=#{analysis}
		 AND p.state&lt;&gt;'SOURCE_UNAVAILABLE' AND p.redacted_at IS NULL
		 AND NOT EXISTS (SELECT 1 FROM agent_sources s JOIN assets a ON a.owner_id=s.owner_id AND a.id=s.asset_id
			WHERE s.owner_id=p.owner_id AND s.run_id=p.analysis_id AND a.delete_requested_at IS NOT NULL)
		 <if test="cursor != null">AND (p.created_at &lt; #{cursor.createdAt}
			OR (p.created_at=#{cursor.createdAt} AND p.id &lt; #{cursor.id}))</if>
		 ORDER BY p.created_at DESC,p.id DESC LIMIT #{count}
		</script>
		""")
	List<Row> list(@Param("owner") UUID owner, @Param("analysis") UUID analysis, @Param("cursor") PageCursor cursor, @Param("count") int count);

	@Insert("""
		INSERT INTO plan_confirmations (id,owner_id,plan_id,plan_revision,input_id,input_sha256,sources_sha256,
			calendar_revision,actions_sha256,expires_at,created_at)
		VALUES (#{id},#{ownerId},#{planId},#{planRevision},#{inputId},#{inputSha256},#{sourcesSha256},
			#{calendarRevision},#{actionsSha256},#{expiresAt},#{createdAt})
		""")
	void insertConfirmation(Confirmation confirmation);
	@Select("SELECT " + CONFIRMATION + " FROM plan_confirmations WHERE owner_id=#{owner} AND plan_id=#{plan} AND id=#{id}")
	Confirmation confirmation(@Param("owner") UUID owner, @Param("plan") UUID plan, @Param("id") UUID id);
	@Select("SELECT " + CONFIRMATION + " FROM plan_confirmations WHERE owner_id=#{owner} AND plan_id=#{plan} AND id=#{id} FOR UPDATE")
	Confirmation lockConfirmation(@Param("owner") UUID owner, @Param("plan") UUID plan, @Param("id") UUID id);
	@Update("""
		UPDATE plan_confirmations SET invalidated_at=#{now}
		WHERE owner_id=#{owner} AND plan_id=#{plan} AND consumed_at IS NULL AND invalidated_at IS NULL
		""")
	void invalidateConfirmations(@Param("owner") UUID owner, @Param("plan") UUID plan, @Param("now") Instant now);
	@Update("""
		UPDATE plan_confirmations SET consumed_at=#{now}
		WHERE owner_id=#{ownerId} AND id=#{id} AND consumed_at IS NULL AND invalidated_at IS NULL AND expires_at>#{now}
		""")
	int consume(@Param("ownerId") UUID owner, @Param("id") UUID id, @Param("now") Instant now);

	@Insert("""
		INSERT INTO plan_submissions (id,owner_id,plan_id,confirmation_id,request_hash,state,attempt_token,lease_until,created_at,updated_at)
		VALUES (#{id},#{ownerId},#{planId},#{confirmationId},#{requestHash},'PROCESSING',#{attemptToken},#{leaseUntil},#{createdAt},#{updatedAt})
		""")
	void insertSubmission(Submission submission);
	@Select("SELECT " + SUBMISSION + " FROM plan_submissions WHERE owner_id=#{owner} AND id=#{id}")
	Submission submission(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT " + SUBMISSION + " FROM plan_submissions WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
	Submission lockSubmission(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT " + SUBMISSION + " FROM plan_submissions WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE NOWAIT")
	Submission tryLockSubmission(@Param("owner") UUID owner, @Param("id") UUID id);
	@Update("""
		UPDATE plan_submissions SET state='PROCESSING',attempt_token=#{token},lease_until=#{until},
			problem=NULL,updated_at=#{now} WHERE owner_id=#{owner} AND id=#{id} AND state<>'COMPLETED'
		""")
	int restartSubmission(@Param("owner") UUID owner, @Param("id") UUID id, @Param("token") UUID token,
		@Param("until") Instant until, @Param("now") Instant now);
	@Update("""
		UPDATE plan_submissions SET state='COMPLETED',result_json=#{result},updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND attempt_token=#{row.attemptToken} AND state='PROCESSING'
		""")
	int completeSubmission(@Param("row") Submission row, @Param("result") String result, @Param("now") Instant now);
	@Update("""
		UPDATE plan_submissions SET state='FAILED',problem=#{problem},updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND attempt_token=#{row.attemptToken} AND state='PROCESSING'
		""")
	int failSubmission(@Param("row") Submission row, @Param("problem") String problem, @Param("now") Instant now);

	@Insert("""
		INSERT INTO plan_resources (owner_id,plan_id,item_id,task_id,event_id,generated_title_sha256,generated_notes_sha256)
		VALUES (#{ownerId},#{planId},#{itemId},#{taskId},#{eventId},#{generatedTitleSha256},#{generatedNotesSha256})
		""")
	void resource(ResourceRow row);
	@Select("""
		SELECT owner_id,plan_id,item_id,task_id,event_id,generated_title_sha256,generated_notes_sha256,
			task_edited_content_retained,event_edited_content_retained,notification_edited_content_retained,redacted_at
		FROM plan_resources WHERE owner_id=#{owner} AND plan_id=#{plan} ORDER BY task_id
		""")
	List<ResourceRow> resources(@Param("owner") UUID owner, @Param("plan") UUID plan);
	@Select("""
		SELECT p.id FROM plan_drafts p WHERE p.owner_id=#{owner} AND p.analysis_id IN
			(SELECT run_id FROM agent_sources WHERE owner_id=#{owner} AND asset_id=#{asset})
		ORDER BY p.id
		""")
	List<UUID> derived(@Param("owner") UUID owner, @Param("asset") UUID asset);
	@Update("""
		UPDATE plan_drafts SET state='SOURCE_UNAVAILABLE',revision=revision+1,updated_at=#{now}
		WHERE owner_id=#{owner} AND id=#{id} AND state<>'SOURCE_UNAVAILABLE'
		""")
	void invalidate(@Param("owner") UUID owner, @Param("id") UUID id, @Param("now") Instant now);
	@Update("""
		UPDATE plan_drafts SET body_json=NULL,sources_json=NULL,redacted_at=#{now},updated_at=#{now}
		WHERE owner_id=#{owner} AND id=#{id} AND state='SOURCE_UNAVAILABLE' AND redacted_at IS NULL
		""")
	void purge(@Param("owner") UUID owner, @Param("id") UUID id, @Param("now") Instant now);
	@Select("SELECT title,notes FROM learning_tasks WHERE owner_id=#{owner} AND id=#{id}")
	Content taskContent(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT title,notes FROM calendar_events WHERE owner_id=#{owner} AND id=#{id}")
	Content eventContent(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT id,event_title AS title FROM notifications WHERE owner_id=#{owner} AND event_id=#{event} ORDER BY id")
	List<NoticeContent> noticeContents(@Param("owner") UUID owner, @Param("event") UUID event);
	@Select("SELECT COUNT(*) FROM learning_task_completions WHERE owner_id=#{owner} AND task_id=#{task}")
	long completions(@Param("owner") UUID owner, @Param("task") UUID task);
	@Update("""
		UPDATE learning_tasks SET title=#{body.title},notes=#{body.notes},version=version+1,updated_at=#{now}
		WHERE owner_id=#{ownerId} AND id=#{taskId}
		""")
	int redactTask(@Param("ownerId") UUID owner, @Param("taskId") UUID task, @Param("body") Content body, @Param("now") Instant now);
	@Update("""
		UPDATE calendar_events SET title=#{body.title},notes=#{body.notes},version=version+1,updated_at=#{now},
			reminder_one_hour=FALSE,reminder_one_day=FALSE,reminder_settings_version=reminder_settings_version+1
		WHERE owner_id=#{ownerId} AND id=#{eventId}
		""")
	int redactEvent(@Param("ownerId") UUID owner, @Param("eventId") UUID event, @Param("body") Content body, @Param("now") Instant now);
	@Update("UPDATE notifications SET event_title='Source removed' WHERE owner_id=#{owner} AND id=#{id}")
	void redactNotice(@Param("owner") UUID owner, @Param("id") UUID id);
	@Update("""
		UPDATE plan_resources SET redacted_at=#{now},task_edited_content_retained=#{taskRetained},
			event_edited_content_retained=#{eventRetained},notification_edited_content_retained=#{noticesRetained}
		WHERE owner_id=#{row.ownerId} AND plan_id=#{row.planId} AND item_id=#{row.itemId} AND redacted_at IS NULL
		""")
	int redacted(@Param("row") ResourceRow row, @Param("taskRetained") boolean taskRetained,
		@Param("eventRetained") boolean eventRetained, @Param("noticesRetained") int noticesRetained, @Param("now") Instant now);
}
