package dev.offerflow.assets;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.common.PageCursor;
import dev.offerflow.assets.AssetModels.*;

@Mapper
public interface AssetMapper {
	String COLUMNS = """
		id,owner_id,application_id,interview_id,file_name,declared_content_type,kind,expected_bytes,object_key,
		upload_state,upload_token,sha256,received_bytes,upload_failure,verification_job_id,cleanup_job_id,
		delete_requested_at,version,created_at,updated_at,upload_expires_at
		""";

	@Select("SELECT COUNT(*) FROM interviews WHERE owner_id=#{owner} AND application_id=#{application} AND id=#{interview}")
	int interview(@Param("owner") UUID owner, @Param("application") UUID application, @Param("interview") UUID interview);

	@Select("SELECT " + COLUMNS + " FROM assets WHERE owner_id=#{owner} AND id=#{id}")
	Row row(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + COLUMNS + " FROM assets WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
	Row lock(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("<script> SELECT " + COLUMNS + """
		 FROM assets WHERE owner_id=#{owner} AND application_id=#{application} AND interview_id=#{interview}
		<if test="cursor != null">
			AND (created_at &lt; #{cursor.createdAt} OR (created_at=#{cursor.createdAt} AND id &lt; #{cursor.id}))
		</if>
		ORDER BY created_at DESC,id DESC LIMIT #{count}
		</script>
		""")
	List<Row> list(@Param("owner") UUID owner, @Param("application") UUID application, @Param("interview") UUID interview,
		@Param("cursor") PageCursor cursor, @Param("count") int count);

	@Insert("""
		INSERT INTO assets (id,owner_id,application_id,interview_id,file_name,declared_content_type,kind,
			expected_bytes,object_key,created_at,updated_at,upload_expires_at)
		VALUES (#{id},#{owner},#{input.applicationId},#{input.interviewId},#{input.fileName},#{input.declaredContentType},
			#{input.kind},#{input.bytes},#{objectKey},#{now},#{now},#{expires})
		""")
	void insert(@Param("owner") UUID owner, @Param("id") UUID id, @Param("input") Initialize input,
		@Param("objectKey") String objectKey, @Param("now") Instant now, @Param("expires") Instant expires);

	@Update("""
		UPDATE assets SET upload_state='RECEIVING',upload_token=#{token},version=version+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}
			AND upload_state='WAITING' AND delete_requested_at IS NULL
		""")
	int begin(@Param("row") Row row, @Param("token") UUID token, @Param("now") Instant now);

	@Update("""
		UPDATE assets SET upload_state='STORING',sha256=#{digest.sha256},received_bytes=#{digest.bytes},
			version=version+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}
			AND upload_state='RECEIVING' AND delete_requested_at IS NULL
		""")
	int stage(@Param("row") Row row, @Param("digest") Digest digest, @Param("now") Instant now);

	@Update("""
		UPDATE assets SET upload_state=#{state},upload_failure=#{failure},version=version+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}
		""")
	int receipt(@Param("row") Row row, @Param("state") UploadState state, @Param("failure") UploadFailure failure,
		@Param("now") Instant now);

	@Update("""
		UPDATE assets SET verification_job_id=#{job},version=version+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version} AND delete_requested_at IS NULL
		""")
	int verification(@Param("row") Row row, @Param("job") UUID job, @Param("now") Instant now);

	@Update("""
		UPDATE assets SET cleanup_job_id=#{job},delete_requested_at=COALESCE(delete_requested_at,#{now}),
			version=version+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}
		""")
	int cleanup(@Param("row") Row row, @Param("job") UUID job, @Param("now") Instant now);

	@Update("UPDATE assets SET version=version+1,updated_at=#{now} WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}")
	int touch(@Param("row") Row row, @Param("now") Instant now);

	@Select("SELECT COALESCE(MAX(run_number),0) FROM asset_runs WHERE owner_id=#{owner} AND asset_id=#{id} AND purpose=#{purpose}")
	int runNumber(@Param("owner") UUID owner, @Param("id") UUID id, @Param("purpose") Purpose purpose);

	@Insert("""
		INSERT INTO asset_runs (id,owner_id,asset_id,purpose,run_number,job_id,created_at)
		VALUES (#{id},#{owner},#{asset},#{purpose},#{number},#{job},#{now})
		""")
	void run(@Param("id") UUID id, @Param("owner") UUID owner, @Param("asset") UUID asset, @Param("purpose") Purpose purpose,
		@Param("number") int number, @Param("job") UUID job, @Param("now") Instant now);

	@Select("SELECT id,owner_id,asset_id,purpose,run_number,job_id,created_at FROM asset_runs WHERE owner_id=#{owner} AND job_id=#{job}")
	Run runByJob(@Param("owner") UUID owner, @Param("job") UUID job);

	@Select("""
		SELECT result_json FROM job_steps
		WHERE owner_id=#{owner} AND job_id=#{job} AND step_order=0 AND state='COMPLETED'
		""")
	String result(@Param("owner") UUID owner, @Param("job") UUID job);

	@Select("""
		SELECT j.id FROM material_parses p JOIN processing_jobs j ON j.owner_id=p.owner_id AND j.id=p.job_id
		WHERE p.owner_id=#{owner} AND p.asset_id=#{asset} AND j.state IN ('QUEUED','RUNNING','RETRY_WAIT')
		ORDER BY j.input_snapshot_id,j.id
		""")
	List<UUID> activeParsingJobs(@Param("owner") UUID owner, @Param("asset") UUID asset);

	@Select("SELECT " + COLUMNS + """
		 FROM assets WHERE delete_requested_at IS NULL AND verification_job_id IS NULL
		AND upload_expires_at<=UTC_TIMESTAMP(6) ORDER BY upload_expires_at,id LIMIT #{limit}
		""")
	List<Row> abandoned(@Param("limit") int limit);
}
