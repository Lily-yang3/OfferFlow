package dev.offerflow.applications;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import dev.offerflow.common.PageCursor;
import dev.offerflow.applications.ApplicationModels.*;

@Mapper
public interface ApplicationMapper {
	String COLUMNS = "id, company_name, job_title, source, notes, stage, version, material_revision, created_at, updated_at, follow_up_date";

	@Select("SELECT " + COLUMNS + " FROM applications WHERE owner_id = #{owner} AND id = #{id}")
	ApplicationView findOwned(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("""
		<script>
		SELECT id, company_name, job_title, source, notes, stage, version, material_revision, created_at, updated_at, follow_up_date
		FROM applications WHERE owner_id = #{owner}
		<if test="stage != null">AND stage = #{stage}</if>
		<if test="search != null">AND (company_name LIKE #{search} ESCAPE '!' OR job_title LIKE #{search} ESCAPE '!')</if>
		<if test="cursor != null">
			AND (created_at &lt; #{cursor.createdAt} OR (created_at = #{cursor.createdAt} AND id &lt; #{cursor.id}))
		</if>
		ORDER BY created_at DESC, id DESC LIMIT #{count}
		</script>
		""")
	List<ApplicationView> list(@Param("owner") UUID owner, @Param("stage") Stage stage,
		@Param("search") String search, @Param("cursor") PageCursor cursor, @Param("count") int count);

	@Insert("""
		INSERT INTO applications (id, owner_id, company_name, job_title, source, notes, stage, created_at, updated_at, follow_up_date)
		VALUES (#{id}, #{owner}, #{input.companyName}, #{input.jobTitle}, #{input.source}, #{input.notes}, #{input.stage}, #{now}, #{now}, #{input.followUpDate})
		""")
	void insert(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") CreateApplication input, @Param("now") Instant now);

	@Update("""
		UPDATE applications SET stage = #{input.stage}, version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{input.version}
		""")
	int changeStage(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") ChangeStage input, @Param("now") Instant now);

	@Update("""
		UPDATE applications SET company_name = #{input.companyName}, job_title = #{input.jobTitle},
		source = #{input.source}, notes = #{input.notes}, stage = #{input.stage}, follow_up_date = #{input.followUpDate},
		version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{input.version}
		""")
	int edit(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") EditApplication input, @Param("now") Instant now);

	@Insert("""
		INSERT INTO application_stage_history (owner_id, application_id, application_version, from_stage, to_stage, changed_at)
		VALUES (#{owner}, #{id}, #{version}, #{from}, #{to}, #{now})
		""")
	void insertStage(@Param("owner") UUID owner, @Param("id") UUID id, @Param("version") long version,
		@Param("from") Stage from, @Param("to") Stage to, @Param("now") Instant now);

	@Select("""
		<script>
		SELECT application_version, from_stage, to_stage, changed_at FROM application_stage_history
		WHERE owner_id = #{owner} AND application_id = #{id}
		<if test="before != null">AND application_version &lt; #{before}</if>
		ORDER BY application_version DESC LIMIT #{count}
		</script>
		""")
	List<StageHistory> history(@Param("owner") UUID owner, @Param("id") UUID id,
		@Param("before") Long before, @Param("count") int count);

	@Update("""
		UPDATE applications SET version = version + 1, updated_at = #{now}, material_revision = material_revision + #{materialIncrement}
		WHERE owner_id = #{owner} AND id = #{id} AND version = #{version}
		""")
	int reserveVersion(@Param("owner") UUID owner, @Param("id") UUID id, @Param("version") long version,
		@Param("materialIncrement") int materialIncrement, @Param("now") Instant now);

	@Insert("INSERT INTO jd_snapshots (id, owner_id, content, created_at) VALUES (#{id}, #{owner}, #{content}, #{now})")
	void insertJd(@Param("owner") UUID owner, @Param("id") UUID id, @Param("content") String content, @Param("now") Instant now);

	@Insert("INSERT INTO resume_versions (id, owner_id, content, created_at) VALUES (#{id}, #{owner}, #{content}, #{now})")
	void insertResume(@Param("owner") UUID owner, @Param("id") UUID id, @Param("content") String content, @Param("now") Instant now);

	@Insert("""
		INSERT INTO application_material_versions (owner_id, application_id, revision, jd_snapshot_id, resume_version_id, created_at)
		VALUES (#{owner}, #{id}, #{revision}, #{jd}, #{resume}, #{now})
		""")
	void insertMaterials(@Param("owner") UUID owner, @Param("id") UUID id, @Param("revision") int revision,
		@Param("jd") UUID jd, @Param("resume") UUID resume, @Param("now") Instant now);

	@Select("""
		<script>
		SELECT m.revision, m.jd_snapshot_id, m.resume_version_id, j.content AS jd_content,
		r.content AS resume_content, m.created_at
		FROM application_material_versions m
		JOIN jd_snapshots j ON j.owner_id = m.owner_id AND j.id = m.jd_snapshot_id
		JOIN resume_versions r ON r.owner_id = m.owner_id AND r.id = m.resume_version_id
		WHERE m.owner_id = #{owner} AND m.application_id = #{id}
		<if test="before != null">AND m.revision &lt; #{before}</if>
		ORDER BY m.revision DESC LIMIT #{count}
		</script>
		""")
	List<MaterialView> materials(@Param("owner") UUID owner, @Param("id") UUID id,
		@Param("before") Integer before, @Param("count") int count);

	@Insert("""
		INSERT INTO idempotency_records (owner_id, operation, idempotency_key, request_hash, result_id, created_at)
		VALUES (#{owner}, 'CREATE_APPLICATION', #{key}, #{hash}, #{result}, #{now})
		""")
	void claim(@Param("owner") UUID owner, @Param("key") UUID key, @Param("hash") String hash,
		@Param("result") UUID result, @Param("now") Instant now);

	@Select("""
		SELECT request_hash, result_id FROM idempotency_records
		WHERE owner_id = #{owner} AND operation = 'CREATE_APPLICATION' AND idempotency_key = #{key} FOR UPDATE
		""")
	Idempotency replay(@Param("owner") UUID owner, @Param("key") UUID key);

	@Select("""
		<script>
		SELECT i.id, i.round_name, i.status, i.notes, i.version, i.created_at, i.updated_at,
		e.id AS calendar_event_id, e.starts_at AS scheduled_start, e.ends_at AS scheduled_end, e.time_zone AS scheduled_time_zone
		FROM interviews i LEFT JOIN calendar_events e ON e.owner_id = i.owner_id AND e.scheduled_interview_id = i.id
		WHERE i.owner_id = #{owner} AND i.application_id = #{id}
		<if test="cursor != null">
			AND (i.created_at &lt; #{cursor.createdAt} OR (i.created_at = #{cursor.createdAt} AND i.id &lt; #{cursor.id}))
		</if>
		ORDER BY i.created_at DESC, i.id DESC LIMIT #{count}
		</script>
		""")
	List<InterviewView> interviews(@Param("owner") UUID owner, @Param("id") UUID id,
		@Param("cursor") PageCursor cursor, @Param("count") int count);

	@Select("""
		SELECT i.id, i.round_name, i.status, i.notes, i.version, i.created_at, i.updated_at,
		e.id AS calendar_event_id, e.starts_at AS scheduled_start, e.ends_at AS scheduled_end, e.time_zone AS scheduled_time_zone
		FROM interviews i LEFT JOIN calendar_events e ON e.owner_id = i.owner_id AND e.scheduled_interview_id = i.id
		WHERE i.owner_id = #{owner} AND i.application_id = #{application} AND i.id = #{id}
		""")
	InterviewView findInterview(@Param("owner") UUID owner, @Param("application") UUID application, @Param("id") UUID id);

	@Insert("""
		INSERT INTO interviews (id, owner_id, application_id, round_name, status, notes, created_at, updated_at)
		VALUES (#{id}, #{owner}, #{application}, #{input.roundName}, #{input.status}, #{input.notes}, #{now}, #{now})
		""")
	void insertInterview(@Param("owner") UUID owner, @Param("application") UUID application, @Param("id") UUID id,
		@Param("input") InterviewInput input, @Param("now") Instant now);

	@Update("""
		UPDATE interviews SET round_name = #{input.roundName}, status = #{input.status}, notes = #{input.notes},
		version = version + 1, updated_at = #{now}
		WHERE owner_id = #{owner} AND application_id = #{application} AND id = #{id} AND version = #{input.version}
		""")
	int editInterview(@Param("owner") UUID owner, @Param("application") UUID application, @Param("id") UUID id,
		@Param("input") InterviewInput input, @Param("now") Instant now);

	@Update("UPDATE applications SET version = version + 1, updated_at = #{now} WHERE owner_id = #{owner} AND id = #{id}")
	int touch(@Param("owner") UUID owner, @Param("id") UUID id, @Param("now") Instant now);
}
