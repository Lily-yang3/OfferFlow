package dev.offerflow.jobs;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.jobs.JobModels.*;

@Mapper
public interface JobMapper {
	String JOB = "id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,version,request_id,created_at,updated_at";
	String STEP = "id,owner_id,job_id,step_order,name,state,attempt,max_attempts,generation,worker_id,lease_until,next_attempt_at,result_id,result_json,last_error,updated_at";
	String OUTBOX = "id,owner_id,job_id,step_id,attempt,state,publish_attempts,publish_limit,generation,publisher_id,lease_until,available_at,last_error";

	@Select("SELECT UTC_TIMESTAMP(6)")
	Instant now();

	@Insert("""
		INSERT INTO job_input_snapshots (id,owner_id,content_hash,content,created_at)
		VALUES (#{id},#{owner},#{hash},#{content},#{now})
		ON DUPLICATE KEY UPDATE content_hash=job_input_snapshots.content_hash
		""")
	void reserveInput(@Param("owner") UUID owner, @Param("id") UUID id, @Param("hash") String hash,
		@Param("content") String content, @Param("now") Instant now);

	@Select("SELECT id,owner_id,revision,content,available FROM job_input_snapshots WHERE owner_id=#{owner} AND content_hash=#{hash} FOR UPDATE")
	InputSnapshot inputByHash(@Param("owner") UUID owner, @Param("hash") String hash);

	@Select("SELECT id,owner_id,revision,content,available FROM job_input_snapshots WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
	InputSnapshot inputForUpdate(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT id,owner_id,revision,content,available FROM job_input_snapshots WHERE owner_id=#{owner} AND id=#{id}")
	InputSnapshot input(@Param("owner") UUID owner, @Param("id") UUID id);

	@Update("UPDATE job_input_snapshots SET available=FALSE,revision=revision+1 WHERE owner_id=#{owner} AND id=#{id} AND revision=#{revision}")
	int invalidateInput(@Param("owner") UUID owner, @Param("id") UUID id, @Param("revision") long revision);

	@Select("SELECT " + JOB + " FROM processing_jobs WHERE owner_id=#{owner} AND operation=#{operation} AND input_snapshot_id=#{input} AND processor_version=#{processor} FOR UPDATE")
	JobRow equivalent(@Param("owner") UUID owner, @Param("operation") String operation, @Param("input") UUID input, @Param("processor") String processor);

	@Select("SELECT " + JOB + " FROM processing_jobs WHERE owner_id=#{owner} AND id=#{id}")
	JobRow job(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + JOB + " FROM processing_jobs WHERE id=#{id}")
	JobRow workerJob(@Param("id") UUID id);

	@Select("SELECT " + JOB + " FROM processing_jobs WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
	JobRow jobForUpdate(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT id FROM processing_jobs WHERE owner_id=#{owner} AND input_snapshot_id=#{input} ORDER BY id")
	List<UUID> jobsForInput(@Param("owner") UUID owner, @Param("input") UUID input);

	@Insert("""
		INSERT INTO processing_jobs (id,owner_id,operation,processor_version,input_snapshot_id,input_revision,definition_hash,state,request_id,created_at,updated_at)
		VALUES (#{id},#{owner},#{spec.operation},#{spec.processorVersion},#{input.id},#{input.revision},#{hash},'QUEUED',#{request},#{now},#{now})
		""")
	void insertJob(@Param("owner") UUID owner, @Param("id") UUID id, @Param("spec") Spec spec, @Param("input") InputSnapshot input,
		@Param("hash") String hash, @Param("request") UUID request, @Param("now") Instant now);

	@Update("UPDATE processing_jobs SET state=#{state},version=version+1,updated_at=#{now} WHERE owner_id=#{job.ownerId} AND id=#{job.id} AND version=#{job.version}")
	int state(@Param("job") JobRow job, @Param("state") JobState state, @Param("now") Instant now);

	@Insert("""
		INSERT INTO job_steps (id,owner_id,job_id,step_order,name,state,max_attempts,next_attempt_at,created_at,updated_at)
		VALUES (#{id},#{owner},#{job},#{order},#{name},#{state},#{attempts},#{due},#{now},#{now})
		""")
	void insertStep(@Param("owner") UUID owner, @Param("job") UUID job, @Param("id") UUID id, @Param("order") int order,
		@Param("name") String name, @Param("state") StepState state, @Param("attempts") int attempts, @Param("due") Instant due, @Param("now") Instant now);

	@Select("SELECT " + STEP + " FROM job_steps WHERE owner_id=#{owner} AND job_id=#{job} ORDER BY step_order")
	List<Step> steps(@Param("owner") UUID owner, @Param("job") UUID job);

	@Select("SELECT " + STEP + " FROM job_steps WHERE owner_id=#{owner} AND job_id=#{job} AND id=#{id} FOR UPDATE")
	Step stepForUpdate(@Param("owner") UUID owner, @Param("job") UUID job, @Param("id") UUID id);

	@Update("""
		UPDATE job_steps SET state='RUNNING',attempt=attempt+1,generation=generation+1,worker_id=#{worker},
			lease_until=#{until},next_attempt_at=NULL,last_error=NULL,updated_at=#{now}
		WHERE id=#{step.id} AND generation=#{step.generation} AND state IN ('QUEUED','RETRY_WAIT')
		""")
	int claimStep(@Param("step") Step step, @Param("worker") UUID worker, @Param("until") Instant until, @Param("now") Instant now);

	@Update("UPDATE job_steps SET lease_until=#{until},updated_at=#{now} WHERE id=#{step.id} AND state='RUNNING' AND generation=#{step.generation} AND worker_id=#{step.workerId}")
	int renew(@Param("step") Step step, @Param("until") Instant until, @Param("now") Instant now);

	@Update("""
		UPDATE job_steps SET state='COMPLETED',result_id=#{result},result_json=#{content},
			worker_id=NULL,lease_until=NULL,next_attempt_at=NULL,last_error=NULL,updated_at=#{now}
		WHERE id=#{step.id} AND state='RUNNING' AND generation=#{step.generation} AND worker_id=#{step.workerId}
		""")
	int complete(@Param("step") Step step, @Param("result") UUID result, @Param("content") String content, @Param("now") Instant now);

	@Update("""
		UPDATE job_steps SET state=#{state},worker_id=NULL,lease_until=NULL,next_attempt_at=#{due},last_error=#{failure},updated_at=#{now}
		WHERE id=#{step.id} AND state='RUNNING' AND generation=#{step.generation}
		""")
	int fail(@Param("step") Step step, @Param("state") StepState state, @Param("due") Instant due, @Param("failure") Failure failure, @Param("now") Instant now);

	@Update("UPDATE job_steps SET state='QUEUED',next_attempt_at=#{now},updated_at=#{now} WHERE id=#{id} AND state='BLOCKED'")
	int unblock(@Param("id") UUID id, @Param("now") Instant now);

	@Update("""
		UPDATE job_steps SET state=#{state},generation=generation+1,worker_id=NULL,lease_until=NULL,next_attempt_at=NULL,updated_at=#{now}
		WHERE owner_id=#{owner} AND job_id=#{job} AND state IN ('BLOCKED','QUEUED','RUNNING','RETRY_WAIT')
		""")
	void stopSteps(@Param("owner") UUID owner, @Param("job") UUID job, @Param("state") StepState state, @Param("now") Instant now);

	@Select("SELECT DISTINCT job_id FROM job_steps WHERE state='RUNNING' AND lease_until<=UTC_TIMESTAMP(6) ORDER BY job_id LIMIT #{limit}")
	List<UUID> expiredJobs(@Param("limit") int limit);

	@Insert("""
		INSERT INTO outbox_events (id,owner_id,job_id,step_id,attempt,available_at,created_at,updated_at)
		VALUES (#{id},#{owner},#{job},#{step},#{attempt},#{due},#{now},#{now})
		""")
	void enqueue(@Param("id") UUID id, @Param("owner") UUID owner, @Param("job") UUID job, @Param("step") UUID step,
		@Param("attempt") int attempt, @Param("due") Instant due, @Param("now") Instant now);

	@Select("""
		SELECT e.id AS event_id,e.job_id,e.step_id,j.input_snapshot_id,j.input_revision,e.attempt,j.request_id
		FROM outbox_events e JOIN processing_jobs j ON j.owner_id=e.owner_id AND j.id=e.job_id WHERE e.id=#{id}
		""")
	Envelope envelope(@Param("id") UUID id);

	@Select("SELECT " + OUTBOX + " FROM outbox_events WHERE id=#{id} FOR UPDATE")
	OutboxRow outboxForUpdate(@Param("id") UUID id);

	@Select("SELECT " + OUTBOX + " FROM outbox_events WHERE owner_id=#{owner} AND job_id=#{job} ORDER BY created_at,id")
	List<OutboxRow> outbox(@Param("owner") UUID owner, @Param("job") UUID job);

	@Select("""
		SELECT id FROM outbox_events
		WHERE available_at<=UTC_TIMESTAMP(6) AND (state='PENDING' OR (state='PUBLISHING' AND lease_until<=UTC_TIMESTAMP(6)))
		ORDER BY available_at,id LIMIT #{limit}
		""")
	List<UUID> duePublications(@Param("limit") int limit);

	@Update("""
		UPDATE outbox_events SET state='PUBLISHING',publish_attempts=publish_attempts+1,generation=generation+1,
			publisher_id=#{publisher},lease_until=#{until},updated_at=#{now}
		WHERE id=#{row.id} AND generation=#{row.generation}
		""")
	int claimPublication(@Param("row") OutboxRow row, @Param("publisher") UUID publisher, @Param("until") Instant until, @Param("now") Instant now);

	@Update("""
		UPDATE outbox_events SET state=#{state},publisher_id=NULL,lease_until=NULL,available_at=#{due},last_error=#{failure},updated_at=#{now}
		WHERE id=#{row.id} AND generation=#{row.generation}
		""")
	int publicationState(@Param("row") OutboxRow row, @Param("state") PublishState state,
		@Param("due") Instant due, @Param("failure") PublishFailure failure, @Param("now") Instant now);

	@Insert("""
		INSERT INTO outbox_recoveries (event_id,owner_id,job_id,publish_limit,previous_publish_attempts,previous_error,job_version,request_id,created_at)
		VALUES (#{row.id},#{row.ownerId},#{row.jobId},#{limit},#{row.publishAttempts},#{row.lastError},#{version},#{request},#{now})
		""")
	void recordRecovery(@Param("row") OutboxRow row, @Param("limit") int limit, @Param("version") long version,
		@Param("request") UUID request, @Param("now") Instant now);

	@Update("""
		UPDATE outbox_events SET state='PENDING',publish_limit=#{limit},generation=generation+1,
			publisher_id=NULL,lease_until=NULL,available_at=#{due},last_error=NULL,updated_at=#{now}
		WHERE id=#{row.id} AND generation=#{row.generation} AND state='FAILED'
			AND publish_attempts=#{row.publishAttempts} AND publish_limit=#{row.publishLimit}
		""")
	int retryPublication(@Param("row") OutboxRow row, @Param("limit") int limit, @Param("due") Instant due, @Param("now") Instant now);

	@Update("""
		UPDATE outbox_events SET state=#{state},generation=generation+1,publisher_id=NULL,lease_until=NULL,
			available_at=#{due},updated_at=#{now}
		WHERE id=#{row.id} AND generation=#{row.generation} AND state IN ('PUBLISHING','PUBLISHED')
		""")
	int deferPublication(@Param("row") OutboxRow row, @Param("state") PublishState state,
		@Param("due") Instant due, @Param("now") Instant now);
}
