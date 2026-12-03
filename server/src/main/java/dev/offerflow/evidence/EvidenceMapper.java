package dev.offerflow.evidence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;
import dev.offerflow.common.PageCursor;
import dev.offerflow.evidence.EvidenceModels.*;

@Mapper
public interface EvidenceMapper {
	String DOCUMENT = "id,owner_id,asset_id,version,created_at,updated_at";
	String REVISION = """
		id,owner_id,document_id,asset_id,parse_id,version,previous_id,source_version,source_sha256,
		processor_version,simulated,checkpoint_sha256,content_sha256,change_kind,reason,created_at
		""";
	String FRAGMENT = "id,owner_id,document_id,asset_id,parse_id,segment_id,position,start_millis,end_millis,page";

	@Select("SELECT " + DOCUMENT + " FROM evidence_documents WHERE owner_id=#{owner} AND asset_id=#{asset}")
	DocumentRow document(@Param("owner") UUID owner, @Param("asset") UUID asset);

	@Select("SELECT " + DOCUMENT + " FROM evidence_documents WHERE owner_id=#{owner} AND asset_id=#{asset} FOR UPDATE")
	DocumentRow lock(@Param("owner") UUID owner, @Param("asset") UUID asset);

	@Select("SELECT " + REVISION + " FROM evidence_revisions WHERE owner_id=#{owner} AND id=#{id}")
	RevisionRow revision(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + REVISION + " FROM evidence_revisions WHERE owner_id=#{owner} AND document_id=#{document} AND version=#{version}")
	RevisionRow version(@Param("owner") UUID owner, @Param("document") UUID document, @Param("version") long version);

	@Select("SELECT " + REVISION + """
		 FROM evidence_revisions WHERE owner_id=#{owner} AND document_id=#{document} AND parse_id=#{parse}
		ORDER BY version LIMIT 1
		""")
	RevisionRow firstSource(@Param("owner") UUID owner, @Param("document") UUID document, @Param("parse") UUID parse);

	@Select("SELECT " + FRAGMENT + " FROM evidence_fragments WHERE owner_id=#{owner} AND id=#{id}")
	FragmentRow fragment(@Param("owner") UUID owner, @Param("id") UUID id);

	@Select("SELECT " + FRAGMENT + """
		 FROM evidence_fragments WHERE owner_id=#{owner} AND document_id=#{document} AND parse_id=#{parse}
		ORDER BY position
		""")
	List<FragmentRow> fragments(@Param("owner") UUID owner, @Param("document") UUID document, @Param("parse") UUID parse);

	@Select("""
		SELECT f.id,f.position,b.content AS text,b.unrecognized FROM evidence_bodies b
		JOIN evidence_fragments f ON f.owner_id=b.owner_id AND f.id=b.evidence_id
			AND f.document_id=b.document_id AND f.parse_id=b.parse_id
		WHERE b.owner_id=#{owner} AND b.revision_id=#{revision} ORDER BY f.position
		""")
	List<Body> bodies(@Param("owner") UUID owner, @Param("revision") UUID revision);

	@Insert("""
		INSERT INTO evidence_documents (id,owner_id,asset_id,version,created_at,updated_at)
		VALUES (#{id},#{ownerId},#{assetId},#{version},#{createdAt},#{updatedAt})
		""")
	void insertDocument(DocumentRow row);

	@Insert("""
		INSERT INTO evidence_revisions (id,owner_id,document_id,asset_id,parse_id,version,previous_id,
			source_version,source_sha256,processor_version,simulated,checkpoint_sha256,content_sha256,
			change_kind,reason,created_at)
		VALUES (#{id},#{ownerId},#{documentId},#{assetId},#{parseId},#{version},#{previousId},#{sourceVersion},
			#{sourceSha256},#{processorVersion},#{simulated},#{checkpointSha256},#{contentSha256},#{changeKind},#{reason},#{createdAt})
		""")
	void insertRevision(RevisionRow row);

	@Insert("""
		INSERT INTO evidence_fragments (id,owner_id,document_id,asset_id,parse_id,segment_id,position,start_millis,end_millis,page)
		VALUES (#{id},#{ownerId},#{documentId},#{assetId},#{parseId},#{segmentId},#{position},#{startMillis},#{endMillis},#{page})
		""")
	void insertFragment(FragmentRow row);

	@Insert("""
		INSERT INTO evidence_bodies (owner_id,revision_id,document_id,parse_id,evidence_id,content,unrecognized)
		VALUES (#{revision.ownerId},#{revision.id},#{revision.documentId},#{revision.parseId},#{body.id},#{body.text},#{body.unrecognized})
		""")
	void insertBody(@Param("revision") RevisionRow revision, @Param("body") Body body);

	@Update("""
		UPDATE evidence_documents SET version=version+1,updated_at=#{now}
		WHERE owner_id=#{row.ownerId} AND id=#{row.id} AND version=#{row.version}
		""")
	int advance(@Param("row") DocumentRow row, @Param("now") Instant now);

	@Select("<script> SELECT " + REVISION + """
		 FROM evidence_revisions WHERE owner_id=#{owner} AND document_id=#{document}
		<if test="cursor != null">
			AND (created_at &lt; #{cursor.createdAt} OR (created_at=#{cursor.createdAt} AND id &lt; #{cursor.id}))
		</if>
		ORDER BY created_at DESC,id DESC LIMIT #{count}
		</script>
		""")
	List<RevisionRow> history(@Param("owner") UUID owner, @Param("document") UUID document,
		@Param("cursor") PageCursor cursor, @Param("count") int count);

	@Select("""
		<script>
		SELECT f.id,a.id AS asset_id,r.id AS revision_id,r.created_at
		FROM evidence_documents d
		JOIN assets a ON a.owner_id=d.owner_id AND a.id=d.asset_id
		JOIN evidence_revisions r ON r.owner_id=d.owner_id AND r.document_id=d.id AND r.version=d.version
		JOIN material_parses p ON p.owner_id=r.owner_id AND p.id=r.parse_id AND p.asset_id=a.id
		JOIN processing_jobs j ON j.owner_id=p.owner_id AND j.id=p.job_id
		JOIN job_input_snapshots i ON i.owner_id=j.owner_id AND i.id=j.input_snapshot_id
		JOIN processing_jobs v ON v.owner_id=a.owner_id AND v.id=a.verification_job_id
		JOIN job_input_snapshots vi ON vi.owner_id=v.owner_id AND vi.id=v.input_snapshot_id
		JOIN evidence_bodies b ON b.owner_id=r.owner_id AND b.revision_id=r.id
		JOIN evidence_fragments f ON f.owner_id=b.owner_id AND f.id=b.evidence_id
			AND f.document_id=b.document_id AND f.parse_id=b.parse_id
		WHERE d.owner_id=#{owner} AND a.application_id=#{application} AND a.interview_id=#{interview}
			AND a.delete_requested_at IS NULL AND a.version=r.source_version AND a.sha256=r.source_sha256
			AND p.source_version=r.source_version AND p.source_sha256=r.source_sha256
			AND p.processor_version=r.processor_version AND r.simulated=TRUE
			AND j.state='COMPLETED' AND i.available=TRUE AND i.revision=j.input_revision
			AND v.state='COMPLETED' AND vi.available=TRUE AND vi.revision=v.input_revision
			AND b.unrecognized=FALSE
		<if test="query != null">AND b.content LIKE #{query} ESCAPE '!'</if>
		<if test="cursor != null">
			AND (r.created_at &lt; #{cursor.createdAt} OR (r.created_at=#{cursor.createdAt} AND f.id &lt; #{cursor.id}))
		</if>
		ORDER BY r.created_at DESC,f.id DESC LIMIT #{count}
		</script>
		""")
	List<HitRow> search(@Param("owner") UUID owner, @Param("application") UUID application, @Param("interview") UUID interview,
		@Param("query") String query, @Param("cursor") PageCursor cursor, @Param("count") int count);
}
