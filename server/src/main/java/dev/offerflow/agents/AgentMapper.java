package dev.offerflow.agents;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.common.PageCursor;

@Mapper
public interface AgentMapper {
	String RUN = """
		id,owner_id,application_id,interview_id,model_version,scenario,version,input_revision,execution_sequence,
		action_sequence,tool_calls,active_millis,held_millis,unknown_millis,problem,cancelled_at,redacted_at,created_at,updated_at,quote_json
		""";
	String INPUT = "id,owner_id,run_id,revision,content_json,content_sha256,created_at";
	String SOURCE = "owner_id,run_id,input_id,asset_id,asset_version,document_id,revision_id,required_source";
	String EXECUTION = "id,owner_id,run_id,input_id,sequence,job_id,created_at";
	String ACTION = """
		id,owner_id,run_id,execution_id,input_id,sequence,kind,name,parent_id,tool_index,step_id,generation,worker_id,
		reservation_id,state,request_json,response_json,summary,problem,allowance_millis,elapsed_millis,started_at,finished_at,provider_state_json
		""";

	@Select("SELECT " + RUN + " FROM agent_runs WHERE owner_id=#{owner} AND id=#{id}")
	Row row(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT " + RUN + " FROM agent_runs WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
	Row lock(@Param("owner") UUID owner, @Param("id") UUID id);
	@Insert("""
		INSERT INTO agent_runs (id,owner_id,application_id,interview_id,model_version,scenario,created_at,updated_at,quote_json)
		VALUES (#{id},#{ownerId},#{applicationId},#{interviewId},#{modelVersion},#{scenario},#{createdAt},#{updatedAt},#{quoteJson})
		""")
	void insert(Row row);

	@Insert("""
		INSERT INTO agent_inputs (id,owner_id,run_id,revision,content_json,content_sha256,created_at)
		VALUES (#{id},#{ownerId},#{runId},#{revision},#{contentJson},#{contentSha256},#{createdAt})
		""")
	void insertInput(InputRow row);
	@Select("SELECT " + INPUT + " FROM agent_inputs WHERE owner_id=#{owner} AND id=#{id}")
	InputRow input(@Param("owner") UUID owner, @Param("id") UUID id);
	@Insert("""
		INSERT INTO agent_sources (owner_id,run_id,input_id,asset_id,asset_version,document_id,revision_id,required_source)
		VALUES (#{ownerId},#{runId},#{inputId},#{assetId},#{assetVersion},#{documentId},#{revisionId},#{requiredSource})
		""")
	void insertSource(SourceRow source);
	@Select("SELECT " + SOURCE + " FROM agent_sources WHERE owner_id=#{owner} AND input_id=#{input} ORDER BY asset_id")
	List<SourceRow> sources(@Param("owner") UUID owner, @Param("input") UUID input);
	@Select("SELECT DISTINCT asset_id FROM agent_sources WHERE owner_id=#{owner} AND run_id=#{run} ORDER BY asset_id")
	@Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
	List<UUID> assets(@Param("owner") UUID owner, @Param("run") UUID run);

	@Insert("""
		INSERT INTO agent_executions (id,owner_id,run_id,input_id,sequence,job_id,created_at)
		VALUES (#{id},#{ownerId},#{runId},#{inputId},#{sequence},#{jobId},#{createdAt})
		""")
	void insertExecution(Execution row);
	@Select("SELECT " + EXECUTION + " FROM agent_executions WHERE owner_id=#{owner} AND run_id=#{run} ORDER BY sequence DESC LIMIT 1")
	Execution current(@Param("owner") UUID owner, @Param("run") UUID run);
	@Select("SELECT " + EXECUTION + " FROM agent_executions WHERE owner_id=#{owner} AND job_id=#{job}")
	Execution byJob(@Param("owner") UUID owner, @Param("job") UUID job);
	@Select("SELECT " + EXECUTION + " FROM agent_executions WHERE owner_id=#{owner} AND run_id=#{run} ORDER BY sequence")
	List<Execution> executions(@Param("owner") UUID owner, @Param("run") UUID run);
	@Update("""
		UPDATE agent_runs SET version=version+1,input_revision=#{revision},execution_sequence=execution_sequence+1,
			problem=NULL,cancelled_at=NULL,updated_at=#{now} WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}
		""")
	int advance(@Param("row") Row row, @Param("revision") int revision, @Param("now") Instant now);

	@Select("SELECT " + ACTION + " FROM agent_actions WHERE owner_id=#{owner} AND run_id=#{run} ORDER BY sequence")
	List<Action> actions(@Param("owner") UUID owner, @Param("run") UUID run);
	@Select("SELECT " + ACTION + " FROM agent_actions WHERE owner_id=#{owner} AND id=#{id}")
	Action action(@Param("owner") UUID owner, @Param("id") UUID id);
	@Insert("""
		INSERT INTO agent_actions (id,owner_id,run_id,execution_id,input_id,sequence,kind,name,parent_id,tool_index,
			step_id,generation,worker_id,reservation_id,state,request_json,allowance_millis,started_at)
		VALUES (#{id},#{ownerId},#{runId},#{executionId},#{inputId},#{sequence},#{kind},#{name},#{parentId},#{toolIndex},
			#{stepId},#{generation},#{workerId},#{reservationId},'STARTED',#{requestJson},#{allowanceMillis},#{startedAt})
		""")
	void insertAction(Action row);
	@Update("""
		UPDATE agent_runs SET version=version+1,action_sequence=action_sequence+1,tool_calls=tool_calls+#{tools},
			held_millis=held_millis+#{allowance},problem=NULL,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}
		""")
	int reserveAction(@Param("row") Row row, @Param("tools") int tools, @Param("allowance") long allowance, @Param("now") Instant now);
	@Update("""
		UPDATE agent_actions SET state=#{state},response_json=#{response},summary=#{summary},problem=#{problem},
			elapsed_millis=#{elapsed},finished_at=#{now},provider_state_json=#{providerState}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND state='STARTED'
		""")
	int finishAction(@Param("row") Action row, @Param("state") ActionState state, @Param("response") String response,
		@Param("summary") String summary, @Param("problem") Problem problem, @Param("elapsed") long elapsed, @Param("now") Instant now,
		@Param("providerState") String providerState);
	@Update("""
		UPDATE agent_runs SET version=version+1,active_millis=active_millis+#{elapsed},
			held_millis=held_millis-#{allowance},unknown_millis=unknown_millis+#{unknown},updated_at=#{now}
		WHERE owner_id=#{owner} AND id=#{run} AND held_millis>=#{allowance}
		""")
	int account(@Param("owner") UUID owner, @Param("run") UUID run, @Param("allowance") long allowance,
		@Param("elapsed") long elapsed, @Param("unknown") long unknown, @Param("now") Instant now);
	@Update("""
		UPDATE agent_actions SET state='REJECTED',problem=#{problem},summary=#{summary},provider_state_json=NULL
		WHERE owner_id=#{owner} AND id=#{id} AND state='COMPLETED'
		""")
	int reject(@Param("owner") UUID owner, @Param("id") UUID id, @Param("problem") Problem problem, @Param("summary") String summary);
	@Update("UPDATE agent_runs SET problem=#{problem},version=version+1,updated_at=#{now} WHERE owner_id=#{owner} AND id=#{id}")
	int problem(@Param("owner") UUID owner, @Param("id") UUID id, @Param("problem") Problem problem, @Param("now") Instant now);
	@Update("UPDATE agent_runs SET cancelled_at=#{now},version=version+1,updated_at=#{now} WHERE owner_id=#{owner} AND id=#{id}")
	int cancel(@Param("owner") UUID owner, @Param("id") UUID id, @Param("now") Instant now);

	@Select("SELECT id FROM applications WHERE owner_id=#{owner} AND id=#{id} FOR SHARE")
	UUID lockApplication(@Param("owner") UUID owner, @Param("id") UUID id);
	@Select("SELECT id FROM interviews WHERE owner_id=#{owner} AND application_id=#{application} AND id=#{id} FOR SHARE")
	UUID lockInterview(@Param("owner") UUID owner, @Param("application") UUID application, @Param("id") UUID id);

	@Select("<script>SELECT " + RUN + """
		 FROM agent_runs r WHERE r.owner_id=#{owner} AND r.application_id=#{application} AND r.interview_id=#{interview}
			AND r.redacted_at IS NULL AND NOT EXISTS (SELECT 1 FROM agent_sources s JOIN assets a
				ON a.owner_id=s.owner_id AND a.id=s.asset_id WHERE s.owner_id=r.owner_id AND s.run_id=r.id AND a.delete_requested_at IS NOT NULL)
		<if test="cursor != null">AND (r.created_at &lt; #{cursor.createdAt} OR (r.created_at=#{cursor.createdAt} AND r.id &lt; #{cursor.id}))</if>
		ORDER BY r.created_at DESC,r.id DESC LIMIT #{count}
		</script>
		""")
	List<Row> list(@Param("owner") UUID owner, @Param("application") UUID application, @Param("interview") UUID interview,
		@Param("cursor") PageCursor cursor, @Param("count") int count);

	@Select("""
		SELECT e.run_id,e.input_id,e.job_id,j.input_snapshot_id AS job_input_id,j.input_revision AS job_input_revision
		FROM agent_executions e JOIN processing_jobs j ON j.owner_id=e.owner_id AND j.id=e.job_id
		WHERE e.owner_id=#{owner} AND e.run_id IN (SELECT run_id FROM agent_sources WHERE owner_id=#{owner} AND asset_id=#{asset})
		ORDER BY j.input_snapshot_id
		""")
	List<DerivedReference> derived(@Param("owner") UUID owner, @Param("asset") UUID asset);
	@Update("UPDATE agent_runs SET redacted_at=#{now},version=version+1,problem='SOURCE_UNAVAILABLE',updated_at=#{now} WHERE owner_id=#{owner} AND id=#{run}")
	int redactRun(@Param("owner") UUID owner, @Param("run") UUID run, @Param("now") Instant now);
	@Update("UPDATE agent_inputs SET content_json=NULL WHERE owner_id=#{owner} AND run_id=#{run}")
	void redactInputs(@Param("owner") UUID owner, @Param("run") UUID run);
	@Update("UPDATE agent_actions SET request_json=NULL,response_json=NULL,summary=NULL,provider_state_json=NULL WHERE owner_id=#{owner} AND run_id=#{run}")
	void redactActions(@Param("owner") UUID owner, @Param("run") UUID run);
	@Update("UPDATE agent_sources SET document_id=NULL,revision_id=NULL WHERE owner_id=#{owner} AND run_id=#{run}")
	void unlinkRevisions(@Param("owner") UUID owner, @Param("run") UUID run);
	@Update("""
		UPDATE job_steps s JOIN agent_executions e ON e.owner_id=s.owner_id AND e.job_id=s.job_id
		SET s.result_json='{"redacted":true}' WHERE e.owner_id=#{owner} AND e.run_id=#{run} AND s.result_json IS NOT NULL
		""")
	void redactReports(@Param("owner") UUID owner, @Param("run") UUID run);
}
