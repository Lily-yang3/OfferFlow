package dev.offerflow.applications;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.common.PageCursor;
import dev.offerflow.applications.ApplicationModels.*;

@Service
@Transactional
public class ApplicationService {
	private final ApplicationMapper mapper;
	private final Clock clock;
	private final JsonMapper json;

	public ApplicationService(ApplicationMapper mapper, Clock clock, JsonMapper json) {
		this.mapper = mapper;
		this.clock = clock;
		this.json = json;
	}

	@Transactional(readOnly = true)
	public ApplicationView detail(UUID owner, UUID id) {
		var application = mapper.findOwned(owner, id);
		if (application == null) throw AppException.notFound();
		return application;
	}

	@Transactional(readOnly = true)
	public Page<ApplicationView> list(UUID owner, Stage stage, String query, String cursor, int limit) {
		var search = query == null || query.isBlank() ? null : "%" + query.strip()
			.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
		return page(mapper.list(owner, stage, search, PageCursor.decode(cursor), limit + 1), limit,
			row -> new PageCursor(row.createdAt(), row.id()));
	}

	public Created create(UUID owner, UUID key, CreateApplication input) {
		checkFollowUpDate(input.followUpDate());
		var id = UUID.randomUUID();
		var now = clock.instant();
		var hash = hash(input);
		try {
			mapper.claim(owner, key, hash, id, now);
		} catch (DuplicateKeyException duplicate) {
			// A locking read sees the committed winner even under REPEATABLE READ.
			var previous = mapper.replay(owner, key);
			if (previous == null) throw new IllegalStateException("Missing committed idempotency record.", duplicate);
			if (!previous.requestHash().equals(hash)) {
				throw new AppException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
			}
			return new Created(previous.resultId());
		}
		mapper.insert(owner, id, input, now);
		appendMaterials(owner, id, 1, input.jdContent(), input.resumeContent(), now);
		mapper.insertStage(owner, id, 0, null, input.stage(), now);
		return new Created(id);
	}

	public ApplicationView changeStage(UUID owner, UUID id, ChangeStage input) {
		var current = detail(owner, id);
		checkVersion(current, input.version());
		if (current.stage() == input.stage()) return current;
		var now = clock.instant();
		if (mapper.changeStage(owner, id, input, now) != 1) throw AppException.conflict();
		mapper.insertStage(owner, id, current.version() + 1, current.stage(), input.stage(), now);
		return detail(owner, id);
	}

	public ApplicationView edit(UUID owner, UUID id, EditApplication input) {
		var current = detail(owner, id);
		checkVersion(current, input.version());
		checkFollowUpDate(input.followUpDate());
		var now = clock.instant();
		if (mapper.edit(owner, id, input, now) != 1) throw AppException.conflict();
		if (current.stage() != input.stage()) mapper.insertStage(owner, id, current.version() + 1, current.stage(), input.stage(), now);
		return detail(owner, id);
	}

	public ApplicationView addMaterials(UUID owner, UUID id, AddMaterials input) {
		var existing = detail(owner, id);
		checkVersion(existing, input.version());
		var now = clock.instant();
		if (mapper.reserveVersion(owner, id, input.version(), 1, now) != 1) throw AppException.conflict();
		appendMaterials(owner, id, existing.materialRevision() + 1, input.jdContent(), input.resumeContent(), now);
		return detail(owner, id);
	}

	private void appendMaterials(UUID owner, UUID id, int revision, String jdContent, String resumeContent, Instant now) {
		var jd = UUID.randomUUID();
		var resume = UUID.randomUUID();
		mapper.insertJd(owner, jd, jdContent, now);
		mapper.insertResume(owner, resume, resumeContent, now);
		mapper.insertMaterials(owner, id, revision, jd, resume, now);
	}

	@Transactional(readOnly = true)
	public MaterialPage materials(UUID owner, UUID id, Integer before, int limit) {
		detail(owner, id);
		var rows = mapper.materials(owner, id, before, limit + 1);
		var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
		return new MaterialPage(items, rows.size() > limit ? items.getLast().revision() : null);
	}

	@Transactional(readOnly = true)
	public HistoryPage history(UUID owner, UUID id, Long before, int limit) {
		detail(owner, id);
		var rows = mapper.history(owner, id, before, limit + 1);
		var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
		return new HistoryPage(items, rows.size() > limit ? items.getLast().applicationVersion() : null);
	}

	@Transactional(readOnly = true)
	public Page<InterviewView> interviews(UUID owner, UUID id, String cursor, int limit) {
		detail(owner, id);
		return page(mapper.interviews(owner, id, PageCursor.decode(cursor), limit + 1), limit,
			row -> new PageCursor(row.createdAt(), row.id()));
	}

	public Created addInterview(UUID owner, UUID application, InterviewInput input) {
		checkVersion(detail(owner, application), input.version());
		var now = clock.instant();
		if (mapper.reserveVersion(owner, application, input.version(), 0, now) != 1) throw AppException.conflict();
		var id = UUID.randomUUID();
		mapper.insertInterview(owner, application, id, input, now);
		return new Created(id);
	}

	@Transactional(readOnly = true)
	public InterviewView interview(UUID owner, UUID application, UUID id) {
		detail(owner, application);
		var result = mapper.findInterview(owner, application, id);
		if (result == null) throw AppException.notFound();
		return result;
	}

	public InterviewView editInterview(UUID owner, UUID application, UUID id, InterviewInput input) {
		interview(owner, application, id);
		var now = clock.instant();
		if (mapper.editInterview(owner, application, id, input, now) != 1) throw AppException.conflict();
		if (mapper.touch(owner, application, now) != 1) throw AppException.notFound();
		return mapper.findInterview(owner, application, id);
	}

	private String hash(CreateApplication input) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(input)));
		} catch (NoSuchAlgorithmException error) {
			throw new IllegalStateException("SHA-256 is required.", error);
		}
	}

	private static void checkVersion(ApplicationView current, long expected) {
		if (current.version() != expected) throw AppException.conflict();
	}

	private static void checkFollowUpDate(LocalDate date) {
		if (date != null && (date.getYear() < 1000 || date.getYear() > 9999)) {
			throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_FOLLOW_UP_DATE", "跟进日期须在 1000-01-01 至 9999-12-31 之间。");
		}
	}

	private static <T> Page<T> page(List<T> rows, int limit, Function<T, PageCursor> cursor) {
		var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
		return new Page<>(items, rows.size() > limit ? cursor.apply(items.getLast()).encode() : null);
	}
}
