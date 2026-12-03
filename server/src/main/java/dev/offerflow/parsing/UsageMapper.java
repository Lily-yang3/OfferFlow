package dev.offerflow.parsing;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.parsing.UsageModels.*;

@Mapper
public interface UsageMapper {
	String COLUMNS = "id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,global_key,owner_key,request_key,"
		+ "currency,price_version,unit_price_micros,maximum_units,reserved_micros,state,actual_units,settled_micros,problem,created_at,settled_at,agent_run_id,call_index";

	@Insert("""
		INSERT INTO usage_budgets (budget_key,owner_id,limit_micros,call_limit) VALUES (#{key},#{owner},#{limit},#{calls})
		ON DUPLICATE KEY UPDATE budget_key=budget_key
		""")
	void ensure(@Param("key") String key, @Param("owner") UUID owner, @Param("limit") long limit, @Param("calls") int calls);

	@Select("SELECT budget_key,owner_id,limit_micros,held_micros,settled_micros,call_limit,calls FROM usage_budgets WHERE budget_key=#{key} FOR UPDATE")
	Budget lockBudget(@Param("key") String key);

	@Update("""
		UPDATE usage_budgets SET held_micros=held_micros+#{amount},calls=calls+1
		WHERE budget_key=#{key} AND calls<call_limit AND held_micros+settled_micros+#{amount}<=limit_micros
		""")
	int hold(@Param("key") String key, @Param("amount") long amount);

	@Update("""
		UPDATE usage_budgets SET held_micros=held_micros-#{reserved},settled_micros=settled_micros+#{actual}
		WHERE budget_key=#{key} AND held_micros>=#{reserved}
		""")
	int settleBudget(@Param("key") String key, @Param("reserved") long reserved, @Param("actual") long actual);

	@Select("SELECT " + COLUMNS + " FROM usage_reservations WHERE owner_id=#{owner} AND id=#{id}")
	Reservation row(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + COLUMNS + " FROM usage_reservations WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
	Reservation lock(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT COUNT(*) FROM usage_reservations WHERE owner_id=#{owner} AND step_id=#{step} AND generation=#{generation} AND call_index=0")
	int execution(@Param("owner") UUID owner, @Param("step") UUID step, @Param("generation") long generation);

	@Insert("""
		INSERT INTO usage_reservations (id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,
			global_key,owner_key,request_key,currency,price_version,unit_price_micros,maximum_units,reserved_micros,state,created_at,agent_run_id,call_index)
		VALUES (#{id},#{ownerId},#{parseId},#{jobId},#{stepId},#{generation},#{workerId},#{attempt},
			#{globalKey},#{ownerKey},#{requestKey},#{currency},#{priceVersion},#{unitPriceMicros},#{maximumUnits},#{reservedMicros},'RESERVED',#{createdAt},#{agentRunId},#{callIndex})
		""")
	void insert(Reservation row);

	@Update("""
		UPDATE usage_reservations SET state='SETTLED',actual_units=#{units},settled_micros=#{amount},problem=#{problem},settled_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND state=#{row.state}
		""")
	int settle(@Param("row") Reservation row, @Param("units") long units, @Param("amount") long amount,
		@Param("problem") ParsingModels.Problem problem, @Param("now") Instant now);

	@Update("""
		UPDATE usage_reservations SET state='UNKNOWN',problem=#{problem}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND state='RESERVED'
		""")
	int unknown(@Param("row") Reservation row, @Param("problem") ParsingModels.Problem problem);

	record Totals(long settledMicros, long reservedMicros, long unknownMicros, int calls) {}
	@Select("""
		SELECT COALESCE(SUM(COALESCE(u.settled_micros,0)),0) AS settled_micros,
			COALESCE(SUM(CASE WHEN u.state='RESERVED' AND s.state='RUNNING' AND s.generation=u.generation
				AND s.worker_id=u.worker_id AND s.lease_until>UTC_TIMESTAMP(6) THEN u.reserved_micros ELSE 0 END),0) AS reserved_micros,
			COALESCE(SUM(CASE WHEN u.state='UNKNOWN' OR (u.state='RESERVED' AND
				(s.state<>'RUNNING' OR s.generation<>u.generation OR s.worker_id IS NULL OR s.worker_id<>u.worker_id
				OR s.lease_until IS NULL OR s.lease_until<=UTC_TIMESTAMP(6))) THEN u.reserved_micros ELSE 0 END),0) AS unknown_micros,
			COUNT(*) AS calls
		FROM usage_reservations u JOIN material_parses p ON p.owner_id=u.owner_id AND p.id=u.parse_id
			JOIN job_steps s ON s.owner_id=u.owner_id AND s.job_id=u.job_id AND s.id=u.step_id
		WHERE u.owner_id=#{owner} AND (p.root_id=#{root} OR p.id=#{root})
		""")
	Totals totals(@Param("owner") UUID owner, @Param("root") UUID root);

	@Select("""
		SELECT COALESCE(SUM(COALESCE(u.settled_micros,0)),0) AS settled_micros,
			COALESCE(SUM(CASE WHEN u.state='RESERVED' AND s.state='RUNNING' AND s.generation=u.generation
				AND s.worker_id=u.worker_id AND s.lease_until>UTC_TIMESTAMP(6) THEN u.reserved_micros ELSE 0 END),0) AS reserved_micros,
			COALESCE(SUM(CASE WHEN u.state='UNKNOWN' OR (u.state='RESERVED' AND
				(s.state<>'RUNNING' OR s.generation<>u.generation OR s.worker_id IS NULL OR s.worker_id<>u.worker_id
				OR s.lease_until IS NULL OR s.lease_until<=UTC_TIMESTAMP(6))) THEN u.reserved_micros ELSE 0 END),0) AS unknown_micros,
			COUNT(*) AS calls
		FROM usage_reservations u JOIN job_steps s ON s.owner_id=u.owner_id AND s.job_id=u.job_id AND s.id=u.step_id
		WHERE u.owner_id=#{owner} AND u.agent_run_id=#{run}
		""")
	Totals agentTotals(@Param("owner") UUID owner, @Param("run") UUID run);

	@Insert("""
		INSERT INTO usage_concurrency_scopes (scope_key,slot_limit) VALUES (#{key},#{limit})
		ON DUPLICATE KEY UPDATE scope_key=scope_key
		""")
	void ensureScope(@Param("key") String key, @Param("limit") int limit);

	@Select("SELECT slot_limit FROM usage_concurrency_scopes WHERE scope_key=#{key} FOR UPDATE")
	int lockScope(@Param("key") String key);

	@Select("""
		<script>
		SELECT COUNT(*) FROM usage_execution_slots c JOIN job_steps s ON s.owner_id=c.owner_id
			AND s.job_id=c.job_id AND s.id=c.step_id AND s.generation=c.generation AND s.worker_id=c.worker_id
		JOIN processing_jobs j ON j.owner_id=s.owner_id AND j.id=s.job_id
		JOIN job_input_snapshots i ON i.owner_id=j.owner_id AND i.id=j.input_snapshot_id
		WHERE s.state='RUNNING' AND s.lease_until>UTC_TIMESTAMP(6) AND j.state='RUNNING'
			AND i.available=TRUE AND i.revision=j.input_revision
		<if test="owner != null">AND c.owner_id=#{owner}</if>
		</script>
		""")
	int activeSlots(@Param("owner") UUID owner);

	@Select("<script>SELECT COUNT(*) FROM usage_execution_slots <if test=\"owner != null\">WHERE owner_id=#{owner}</if></script>")
	int heldSlots(@Param("owner") UUID owner);

	@Select("""
		SELECT COUNT(*) FROM usage_execution_slots WHERE owner_id=#{owner} AND step_id=#{lease.event.stepId}
			AND generation=#{lease.generation} AND worker_id=#{lease.workerId}
		""")
	int slot(@Param("owner") UUID owner, @Param("lease") dev.offerflow.jobs.JobModels.Lease lease);

	@Insert("""
		INSERT INTO usage_execution_slots (owner_id,job_id,step_id,generation,worker_id,runtime_token)
		VALUES (#{owner},#{lease.event.jobId},#{lease.event.stepId},#{lease.generation},#{lease.workerId},#{token})
		""")
	void insertSlot(@Param("owner") UUID owner, @Param("lease") dev.offerflow.jobs.JobModels.Lease lease, @Param("token") UUID token);

	@Delete("DELETE FROM usage_execution_slots WHERE step_id=#{event.stepId} AND generation=#{generation} AND worker_id=#{workerId}")
	void releaseSlot(dev.offerflow.jobs.JobModels.Lease lease);

	@Select("""
		SELECT c.job_id,j.version AS job_version,c.step_id,c.generation,c.worker_id,c.runtime_token,
			CASE WHEN s.state='RUNNING' AND s.generation=c.generation AND s.worker_id=c.worker_id
				AND s.lease_until>UTC_TIMESTAMP(6) THEN 'ACTIVE' ELSE 'UNKNOWN' END AS state
		FROM usage_execution_slots c JOIN processing_jobs j ON j.owner_id=c.owner_id AND j.id=c.job_id
		JOIN job_steps s ON s.owner_id=c.owner_id AND s.job_id=c.job_id AND s.id=c.step_id
		WHERE c.owner_id=#{owner} ORDER BY c.step_id,c.generation
		""")
	java.util.List<SlotView> slots(@Param("owner") UUID owner);
	@Select("""
		SELECT owner_id,job_id,step_id,generation,worker_id,runtime_token FROM usage_execution_slots
		WHERE owner_id=#{owner} AND step_id=#{step} AND generation=#{generation}
		""")
	Slot slotRow(@Param("owner") UUID owner, @Param("step") UUID step, @Param("generation") long generation);
	@Insert("""
		INSERT INTO usage_slot_recoveries (id,owner_id,job_id,step_id,generation,worker_id,job_version,runtime_token,
			process_id,process_started_at,basis,created_at)
		VALUES (#{id},#{ownerId},#{jobId},#{stepId},#{generation},#{workerId},#{jobVersion},#{runtimeToken},
			#{processId},#{processStartedAt},#{basis},#{createdAt})
		""")
	void recordRecovery(Recovery recovery);
	@Select("""
		SELECT id,owner_id,job_id,step_id,generation,worker_id,job_version,runtime_token,
			process_id,process_started_at,basis,created_at FROM usage_slot_recoveries WHERE owner_id=#{owner} AND id=#{id}
		""")
	Recovery recovery(@Param("owner") UUID owner, @Param("id") UUID id);
	@Delete("""
		DELETE FROM usage_execution_slots WHERE owner_id=#{ownerId} AND job_id=#{jobId} AND step_id=#{stepId}
			AND generation=#{generation} AND worker_id=#{workerId} AND runtime_token=#{runtimeToken}
		""")
	int recoverSlot(Slot slot);
}
