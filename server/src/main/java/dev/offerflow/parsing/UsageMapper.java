package dev.offerflow.parsing;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.parsing.UsageModels.*;

@Mapper
public interface UsageMapper {
	String COLUMNS = "id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,global_key,owner_key,request_key,"
		+ "currency,price_version,unit_price_micros,maximum_units,reserved_micros,state,actual_units,settled_micros,problem,created_at,settled_at";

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

	@Select("SELECT COUNT(*) FROM usage_reservations WHERE owner_id=#{owner} AND step_id=#{step} AND generation=#{generation}")
	int execution(@Param("owner") UUID owner, @Param("step") UUID step, @Param("generation") long generation);

	@Insert("""
		INSERT INTO usage_reservations (id,owner_id,parse_id,job_id,step_id,generation,worker_id,attempt,
			global_key,owner_key,request_key,currency,price_version,unit_price_micros,maximum_units,reserved_micros,state,created_at)
		VALUES (#{id},#{ownerId},#{parseId},#{jobId},#{stepId},#{generation},#{workerId},#{attempt},
			#{globalKey},#{ownerKey},#{requestKey},#{currency},#{priceVersion},#{unitPriceMicros},#{maximumUnits},#{reservedMicros},'RESERVED',#{createdAt})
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
}
