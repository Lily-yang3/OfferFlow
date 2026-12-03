package dev.offerflow.agents;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.agents.AnalysisEvents.*;

@Mapper
public interface AnalysisEventMapper {
	@Insert("INSERT INTO analysis_event_cursors (owner_id,run_id) VALUES (#{owner},#{run})")
	void initialize(@Param("owner") UUID owner, @Param("run") UUID run);

	@Select("SELECT sequence FROM analysis_event_cursors WHERE owner_id=#{owner} AND run_id=#{run}")
	Long cursor(@Param("owner") UUID owner, @Param("run") UUID run);

	@Select("SELECT sequence FROM analysis_event_cursors WHERE owner_id=#{owner} AND run_id=#{run} FOR UPDATE")
	Long lock(@Param("owner") UUID owner, @Param("run") UUID run);

	@Update("UPDATE analysis_event_cursors SET sequence=#{sequence} WHERE owner_id=#{owner} AND run_id=#{run}")
	int advance(@Param("owner") UUID owner, @Param("run") UUID run, @Param("sequence") long sequence);

	@Insert("""
		INSERT INTO analysis_events (owner_id,run_id,sequence,phase,run_version,job_version,
			execution_sequence,input_revision,action_sequence,created_at)
		VALUES (#{owner},#{event.runId},#{event.sequence},#{event.phase},#{event.runVersion},#{event.jobVersion},
			#{event.executionSequence},#{event.inputRevision},#{event.actionSequence},#{event.createdAt})
		""")
	void insert(@Param("owner") UUID owner, @Param("event") Event event);

	@Delete("""
		DELETE FROM analysis_events WHERE owner_id=#{owner} AND run_id=#{run}
			AND (sequence<=#{before} OR created_at<#{cutoff})
		""")
	void prune(@Param("owner") UUID owner, @Param("run") UUID run, @Param("before") long before, @Param("cutoff") Instant cutoff);

	@Select("""
		SELECT run_id,sequence,phase,run_version,job_version,execution_sequence,input_revision,action_sequence,created_at
		FROM analysis_events WHERE owner_id=#{owner} AND run_id=#{run} AND sequence>#{after} AND created_at>=#{cutoff}
		ORDER BY sequence LIMIT #{limit}
		""")
	List<Event> after(@Param("owner") UUID owner, @Param("run") UUID run, @Param("after") long after,
		@Param("cutoff") Instant cutoff, @Param("limit") int limit);

	@Delete("DELETE FROM analysis_events WHERE owner_id=#{owner} AND run_id=#{run}")
	void purge(@Param("owner") UUID owner, @Param("run") UUID run);
}
