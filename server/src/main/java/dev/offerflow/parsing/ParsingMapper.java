package dev.offerflow.parsing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.common.PageCursor;
import dev.offerflow.parsing.ParsingModels.*;

@Mapper
public interface ParsingMapper {
	String COLUMNS = "id,owner_id,asset_id,COALESCE(root_id,id) AS root_id,previous_id,job_id,source_version,source_sha256,media_json,"
		+ "scenario,processor_version,quote_json,problem,created_at";

	@Select("SELECT " + COLUMNS + " FROM material_parses WHERE owner_id=#{owner} AND id=#{id}")
	Row row(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + COLUMNS + " FROM material_parses WHERE owner_id=#{owner} AND job_id=#{job}")
	Row byJob(@Param("owner") UUID owner, @Param("job") UUID job);

	@Select("SELECT COUNT(*) FROM material_parses WHERE owner_id=#{owner} AND previous_id=#{id}")
	int successors(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("""
		SELECT COUNT(*) FROM material_parses p JOIN processing_jobs j ON j.owner_id=p.owner_id AND j.id=p.job_id
		WHERE p.owner_id=#{owner} AND p.asset_id=#{asset} AND j.state IN ('QUEUED','RUNNING','RETRY_WAIT')
		""")
	int active(@Param("owner") UUID owner, @Param("asset") UUID asset);

	@Select("<script> SELECT " + COLUMNS + """
		 FROM material_parses WHERE owner_id=#{owner} AND asset_id=#{asset}
		<if test="cursor != null">
			AND (created_at &lt; #{cursor.createdAt} OR (created_at=#{cursor.createdAt} AND id &lt; #{cursor.id}))
		</if>
		ORDER BY created_at DESC,id DESC LIMIT #{count}
		</script>
		""")
	List<Row> list(@Param("owner") UUID owner, @Param("asset") UUID asset, @Param("cursor") PageCursor cursor, @Param("count") int count);

	@Insert("""
		INSERT INTO material_parses (id,owner_id,asset_id,root_id,previous_id,job_id,source_version,source_sha256,
			media_json,scenario,processor_version,quote_json,created_at)
		VALUES (#{id},#{ownerId},#{assetId},NULLIF(#{rootId},#{id}),#{previousId},#{jobId},#{sourceVersion},#{sourceSha256},
			#{mediaJson},#{scenario},#{processorVersion},#{quoteJson},#{createdAt})
		""")
	void insert(Row row);

	@Update("UPDATE material_parses SET problem=#{problem} WHERE owner_id=#{owner} AND id=#{id}")
	int problem(@Param("owner") UUID owner, @Param("id") UUID id, @Param("problem") Problem problem);
}
