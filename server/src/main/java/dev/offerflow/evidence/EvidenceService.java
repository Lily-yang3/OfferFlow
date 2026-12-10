package dev.offerflow.evidence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.validation.annotation.Validated;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.*;
import dev.offerflow.common.*;
import dev.offerflow.common.ListQuery.Page;
import dev.offerflow.evidence.EvidenceModels.*;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import dev.offerflow.providers.ProviderChoice;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class EvidenceService {
	private final EvidenceMapper mapper;
	private final AssetMapper assetMapper;
	private final AssetService assets;
	private final ParsingMapper parsingMapper;
	private final ParsingService parses;
	private final JobService jobs;
	private final JobMapper jobMapper;
	private final IdempotencyMapper idempotency;
	private final JsonMapper json;

	public EvidenceService(EvidenceMapper mapper, AssetMapper assetMapper, AssetService assets,
			ParsingMapper parsingMapper, ParsingService parses, JobService jobs, JobMapper jobMapper,
			IdempotencyMapper idempotency, JsonMapper json) {
		this.mapper = mapper; this.assetMapper = assetMapper; this.assets = assets; this.parsingMapper = parsingMapper;
		this.parses = parses; this.jobs = jobs; this.jobMapper = jobMapper; this.idempotency = idempotency; this.json = json;
	}

	private record ImportCommand(UUID assetId, Import input) {}
	private record EditCommand(UUID evidenceId, Edit input) {}

	public Document importParse(@NotNull UUID owner, @NotNull UUID asset, @NotNull UUID key, @NotNull @Valid Import input) {
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "IMPORT_EVIDENCE", key, new ImportCommand(asset, input), candidate);
		if (!candidate.equals(previous)) return revision(owner, asset, previous);
		var original = lockedOriginal(owner, asset);
		if (original.version() != input.assetVersion()) throw AppException.conflict();
		var source = lockedSource(owner, original, input.parseId());
		if (!ProviderChoice.acknowledged(ProviderChoice.parsing(source.processorVersion()),
				input.demoAcknowledged(), input.sourceAcknowledged())) {
			throw new AppException(HttpStatus.BAD_REQUEST, "SOURCE_ACKNOWLEDGEMENT_REQUIRED", "请明确确认所选解析来源与定位限制。");
		}
		if (source.job().version() != input.parseJobVersion()) throw AppException.conflict();
		var document = mapper.lock(owner, asset);
		if ((document == null ? 0 : document.version()) != input.documentVersion()) throw AppException.conflict();
		var current = document == null ? null : current(document);
		if (current != null && current.parseId().equals(source.id())) {
			if (idempotency.bindReservedResult(owner, "IMPORT_EVIDENCE", key, candidate, current.id()) != 1) throw AppException.conflict();
			return view(original, document, current);
		}
		if (document == null) {
			var now = jobMapper.now();
			document = new DocumentRow(UUID.randomUUID(), owner, asset, 0, now, now);
			mapper.insertDocument(document);
		}
		var fragments = mapper.fragments(owner, document.id(), source.id());
		var segments = evidenceSegments(source);
		if (fragments.isEmpty()) {
			var created = new ArrayList<FragmentRow>();
			for (var segment : segments) {
				var fragment = new FragmentRow(UUID.randomUUID(), owner, document.id(), asset, source.id(),
					segment.id(), created.size() + 1, segment.startMillis(), segment.endMillis(), segment.page());
				mapper.insertFragment(fragment); created.add(fragment);
			}
			fragments = List.copyOf(created);
		} else {
			var first = mapper.firstSource(owner, document.id(), source.id());
			if (first == null || !first.checkpointSha256().equals(RequestHash.of(json, source.result()))) {
				throw new IllegalStateException("Imported evidence source checkpoint changed");
			}
			verifyFragments(source, fragments);
		}
		var bodies = new ArrayList<Body>();
		for (int index = 0; index < fragments.size(); index++) {
			var segment = segments.get(index);
			var fragment = fragments.get(index);
			bodies.add(new Body(fragment.id(), fragment.position(), segment.text(), segment.unrecognized()));
		}
		var reason = DemoProvider.VERSION.equals(source.processorVersion()) ? "明确采用已完成的模拟解析；不代表原件内容识别或验证。"
				: dev.offerflow.providers.LocalAsrSettings.VERSION.equals(source.processorVersion())
					? "采用本机 Apple SpeechTranscriber 的实际识别文字；保留原识别错误，时间来自识别器，未经人工核对，不提供可信原件跳转。"
				: source.simulated() ? "明确采用本机协议桩的响应；不是外部识别结果，也没有可靠位置。"
				: "明确采用模型解析结果；文字仍需核对，不具有可靠时间或页码定位。";
		if (segments.size() != source.result().segments().size()) reason += "纯空白分段不生成证据条目，完整返回文本仍保留在解析记录。";
		return append(original, document, current, candidate, source, bodies, ChangeKind.PARSE_IMPORT, reason);
	}

	public Document edit(@NotNull UUID owner, @NotNull UUID evidence, @NotNull UUID key, @NotNull @Valid Edit input) {
		EvidenceRules.text(input.text(), input.unrecognized());
		var reason = EvidenceRules.reason(input.reason());
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "EDIT_EVIDENCE", key, new EditCommand(evidence, input), candidate);
		var fragment = fragment(owner, evidence);
		if (!candidate.equals(previous)) return revision(owner, fragment.assetId(), previous);
		var original = lockedOriginal(owner, fragment.assetId());
		var before = mapper.document(owner, original.id());
		if (before == null) throw AppException.notFound();
		var selected = current(before);
		var source = lockedSource(owner, original, selected.parseId());
		var document = mapper.lock(owner, original.id());
		if (document.version() != input.documentVersion()) throw AppException.conflict();
		if (!selected.parseId().equals(fragment.parseId()) || !document.id().equals(fragment.documentId())) {
			throw conflict("EVIDENCE_OUTDATED", "这条证据不在当前来源中，不能修改旧版本。请先查看当前证据。");
		}
		var current = view(original, document, selected);
		var existing = current.items().stream().filter(item -> item.id().equals(evidence)).findFirst().orElseThrow(AppException::notFound);
		if (existing.text().equals(input.text()) && existing.unrecognized() == input.unrecognized()) {
			throw conflict("EVIDENCE_NO_CHANGE", "文字和无法确认标志未改变，没有创建空修订。");
		}
		var bodies = current.items().stream().map(item -> new Body(item.id(), item.position(),
			item.id().equals(evidence) ? input.text() : item.text(),
			item.id().equals(evidence) ? input.unrecognized() : item.unrecognized())).toList();
		return append(original, document, selected, candidate, source, bodies, ChangeKind.MANUAL_EDIT, reason);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public State get(@NotNull UUID owner, @NotNull UUID asset) {
		var original = live(owner, asset);
		var document = mapper.document(owner, asset);
		return new State(document == null ? null : view(original, document, current(document)));
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, noRollbackFor = AppException.class)
	public Document revision(@NotNull UUID owner, @NotNull UUID asset, @NotNull UUID revision) {
		var original = live(owner, asset);
		var row = mapper.revision(owner, revision);
		var document = mapper.document(owner, asset);
		if (row == null || document == null || !asset.equals(row.assetId()) || !document.id().equals(row.documentId())) {
			throw AppException.notFound();
		}
		return view(original, document, row);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, noRollbackFor = AppException.class)
	public Reference reference(@NotNull UUID owner, @NotNull UUID evidence, @NotNull UUID revision) {
		var fragment = fragment(owner, evidence);
		return reference(revision(owner, fragment.assetId(), revision), evidence);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Page<Revision> history(@NotNull UUID owner, @NotNull UUID asset,
			@Size(max = 200) String cursor, @Min(1) @Max(50) int limit) {
		live(owner, asset);
		var position = PageCursor.decode(cursor);
		var document = mapper.document(owner, asset);
		if (document == null) return new Page<>(List.of(), null);
		var page = ListQuery.page(mapper.history(owner, document.id(), position, limit + 1), limit,
			row -> new PageCursor(row.createdAt(), row.id()));
		return new Page<>(page.items().stream().map(row -> revision(row, document.version())).toList(), page.nextCursor());
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Page<Reference> search(@NotNull UUID owner, @NotNull UUID application, @NotNull UUID interview,
			@Size(max = 200) String query, @Size(max = 200) String cursor, @Min(1) @Max(50) int limit) {
		if (assetMapper.interview(owner, application, interview) != 1) throw AppException.notFound();
		var page = ListQuery.page(mapper.search(owner, application, interview, ListQuery.search(query),
			PageCursor.decode(cursor), limit + 1), limit, row -> new PageCursor(row.createdAt(), row.id()));
		var documents = new HashMap<UUID, Document>();
		var hits = page.items().stream().map(row -> {
			var document = documents.computeIfAbsent(row.revisionId(), id -> revision(owner, row.assetId(), id));
			if (!document.revision().current()) throw new IllegalStateException("Search selected historical evidence");
			return reference(document, row.id());
		}).toList();
		return new Page<>(hits, page.nextCursor());
	}

	private Document append(AssetModels.Row original, DocumentRow document, RevisionRow previous, UUID id,
			ParsingModels.View source, List<Body> bodies, ChangeKind kind, String reason) {
		EvidenceRules.document(bodies);
		var now = jobMapper.now();
		var row = new RevisionRow(id, document.ownerId(), document.id(), original.id(), source.id(),
			Math.addExact(document.version(), 1), previous == null ? null : previous.id(),
			source.sourceVersion(), source.sourceSha256(), source.processorVersion(), source.simulated(),
			RequestHash.of(json, source.result()), RequestHash.of(json, bodies), kind, reason, now);
		mapper.insertRevision(row);
		for (var body : bodies) mapper.insertBody(row, body);
		if (mapper.advance(document, now) != 1) throw AppException.conflict();
		return view(original, mapper.document(document.ownerId(), original.id()), row);
	}

	private Document view(AssetModels.Row original, DocumentRow document, RevisionRow row) {
		var source = source(original.ownerId(), original, row.parseId(), "EVIDENCE_SOURCE_UNAVAILABLE");
		if (row.simulated() != source.simulated() || row.sourceVersion() != source.sourceVersion()
				|| !row.sourceSha256().equals(source.sourceSha256()) || !row.processorVersion().equals(source.processorVersion())
				|| !row.checkpointSha256().equals(RequestHash.of(json, source.result()))) {
			throw new IllegalStateException("Evidence revision source binding changed");
		}
		var fragments = mapper.fragments(original.ownerId(), document.id(), row.parseId());
		verifyFragments(source, fragments);
		var bodies = mapper.bodies(original.ownerId(), row.id());
		try { EvidenceRules.document(bodies); }
		catch (AppException invalid) { throw new IllegalStateException("Invalid stored evidence contents", invalid); }
		if (bodies.size() != fragments.size() || !row.contentSha256().equals(RequestHash.of(json, bodies))) {
			throw new IllegalStateException("Evidence revision contents changed");
		}
		for (int index = 0; index < fragments.size(); index++) {
			if (!fragments.get(index).id().equals(bodies.get(index).id())) throw new IllegalStateException("Evidence identity changed");
		}
		var items = bodies.stream().map(body -> new Fragment(body.id(), body.position(), body.text(), body.unrecognized(),
			new Locator(false, row.simulated() ? "SIMULATED_SOURCE"
				: dev.offerflow.providers.LocalAsrSettings.VERSION.equals(row.processorVersion())
					? "LOCAL_ASR_UNVERIFIED_TIMING" : "PROVIDER_NO_LOCATOR"))).toList();
		return new Document(document.id(), original.id(), original.applicationId(), original.interviewId(),
			original.fileName(), original.kind(), document.version(), revision(row, document.version()), items);
	}

	private ParsingModels.View lockedSource(UUID owner, AssetModels.Row original, UUID parse) {
		var row = parsingMapper.row(owner, parse);
		if (row == null || !original.id().equals(row.assetId())) throw AppException.notFound();
		if (original.verificationJobId() != null) jobs.lockForProjection(owner, original.verificationJobId());
		jobs.lockForProjection(owner, row.jobId());
		return source(owner, original, parse, "PARSING_NOT_COMPLETE");
	}

	private ParsingModels.View source(UUID owner, AssetModels.Row original, UUID parse, String unavailable) {
		assets.readableOriginal(owner, original.id());
		var source = parses.get(owner, parse);
		if (!original.id().equals(source.assetId())) throw AppException.notFound();
		if (source.result() == null || source.sourceVersion() != original.version()
				|| !Objects.equals(source.sourceSha256(), original.sha256())) {
			throw conflict(unavailable, "解析来源尚未有效完成或已失效，不能返回或建立这份证据正文。");
		}
		if (source.simulated() != source.result().simulated() || !(DemoProvider.VERSION.equals(source.processorVersion()) && source.simulated()
				|| ProviderChoice.parsing(source.processorVersion()).protocol()
				|| dev.offerflow.providers.LocalAsrSettings.VERSION.equals(source.processorVersion()) && !source.simulated())) {
			throw new IllegalStateException("Unsupported evidence provenance");
		}
		return source;
	}

	private static void verifyFragments(ParsingModels.View source, List<FragmentRow> fragments) {
		var segments = evidenceSegments(source);
		if (fragments.size() != segments.size()) throw new IllegalStateException("Evidence source fragments changed");
		for (int index = 0; index < segments.size(); index++) {
			var segment = segments.get(index);
			var fragment = fragments.get(index);
			if (fragment.position() != index + 1 || !fragment.segmentId().equals(segment.id())
					|| !Objects.equals(fragment.startMillis(), segment.startMillis())
					|| !Objects.equals(fragment.endMillis(), segment.endMillis()) || !Objects.equals(fragment.page(), segment.page())) {
				throw new IllegalStateException("Evidence source locator changed");
			}
		}
	}

	private static List<ParsingModels.Segment> evidenceSegments(ParsingModels.View source) {
		var segments = source.result().segments();
		return ProviderChoice.parsing(source.processorVersion()).protocol()
			? segments.stream().filter(part -> part.unrecognized() || !EvidenceRules.blank(part.text())).toList() : segments;
	}

	private RevisionRow current(DocumentRow document) {
		var row = mapper.version(document.ownerId(), document.id(), document.version());
		if (row == null) throw new IllegalStateException("Missing current evidence revision");
		return row;
	}
	private FragmentRow fragment(UUID owner, UUID id) {
		var row = mapper.fragment(owner, id); if (row == null) throw AppException.notFound(); return row;
	}
	private AssetModels.Row live(UUID owner, UUID id) {
		var row = assetMapper.row(owner, id);
		if (row == null || row.deleteRequestedAt() != null) throw AppException.notFound();
		return row;
	}
	private AssetModels.Row lockedOriginal(UUID owner, UUID id) {
		var row = assetMapper.lock(owner, id);
		if (row == null || row.deleteRequestedAt() != null) throw AppException.notFound();
		return row;
	}
	private static Revision revision(RevisionRow row, long currentVersion) {
		return new Revision(row.id(), row.version(), row.parseId(), row.previousId(), row.sourceVersion(), row.sourceSha256(),
			row.processorVersion(), row.simulated(), row.checkpointSha256(), row.contentSha256(), row.changeKind(),
			row.reason(), row.createdAt(), row.version() == currentVersion);
	}
	private static Reference reference(Document document, UUID id) {
		var item = document.items().stream().filter(candidate -> candidate.id().equals(id)).findFirst().orElseThrow(AppException::notFound);
		return new Reference(id, document.id(), document.assetId(), document.applicationId(), document.interviewId(),
			document.fileName(), document.modality(), document.currentVersion(), document.revision(), item);
	}
	private UUID reserve(UUID owner, String operation, UUID key, Object input, UUID candidate) {
		var hash = RequestHash.of(json, input);
		idempotency.reserve(owner, operation, key, hash, candidate, jobMapper.now());
		var previous = idempotency.replay(owner, operation, key);
		if (!Objects.equals(previous.requestHash(), hash)) throw conflict("IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
		return previous.resultId();
	}
	private static AppException conflict(String code, String message) { return new AppException(HttpStatus.CONFLICT, code, message); }
}
