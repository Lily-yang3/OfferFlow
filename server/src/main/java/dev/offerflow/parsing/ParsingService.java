package dev.offerflow.parsing;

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
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.providers.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ParsingService {
	public static final String STEP = "material.parse";
	private final ParsingMapper mapper;
	private final AssetMapper assetMapper;
	private final AssetService assets;
	private final JobMapper jobMapper;
	private final JobService jobs;
	private final UsageMapper usageMapper;
	private final UsageBudgetService usage;
	private final IdempotencyMapper idempotency;
	private final ParsingSettings settings;
	private final ProviderAdapter provider;
	private final JsonMapper json;
	private final OpenAiSettings openai;
	private final DmxApiSettings dmx;
	private final LocalAsrProvider local;

	public ParsingService(ParsingMapper mapper, AssetMapper assetMapper, AssetService assets, JobMapper jobMapper,
			JobService jobs, UsageMapper usageMapper, UsageBudgetService usage, IdempotencyMapper idempotency,
			ParsingSettings settings, ProviderAdapter provider, JsonMapper json, OpenAiSettings openai, DmxApiSettings dmx,
			LocalAsrProvider local) {
		this.mapper = mapper; this.assetMapper = assetMapper; this.assets = assets; this.jobMapper = jobMapper;
		this.jobs = jobs; this.usageMapper = usageMapper; this.usage = usage; this.idempotency = idempotency;
		this.settings = settings; this.provider = provider; this.json = json; this.openai = openai; this.dmx = dmx; this.local = local;
	}

	public Capabilities capabilities() {
		var reconciliation = usage.usageReconciliationRequired();
		return new Capabilities(settings.demoEnabled(), openai.enabled() && !reconciliation, DemoProvider.VERSION, openai.mode().name(),
			OpenAiSettings.PARSE_VERSION, List.of("AUDIO", "IMAGE", "PDF"), false, openai.consent(json), reconciliation,
			dmx.capability(DmxApiSettings.Channel.AUDIO, json, reconciliation), local.capability());
	}
	private record CreateCommand(UUID assetId, Create input) {}
	private record RetryCommand(UUID parseId, JobModels.VersionInput input) {}

	public View create(@NotNull UUID owner, @NotNull UUID asset, @NotNull UUID key, @NotNull @Valid Create input) {
		var selected = ProviderChoice.selected(input.provider());
		var version = selected.parseVersion();
		if (DemoProvider.VERSION.equals(version)) enabled(version);
		if (selected != ProviderChoice.DEMO && input.scenario() != Scenario.SUCCESS) {
			throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_PROVIDER_SCENARIO", "真实解析通道不接受模拟故障情景。");
		}
		var candidate = UUID.randomUUID();
		var previous = reserve(owner, "CREATE_MATERIAL_PARSE", key, new CreateCommand(asset, input), candidate);
		if (!candidate.equals(previous)) return get(owner, previous);
		if (OpenAiSettings.PARSE_VERSION.equals(version)) { enabled(version); openai.requireConsent(input.providerConsent(), json); }
		else if (DmxApiSettings.PARSE_VERSION.equals(version)) { enabled(version); dmx.requireConsent(DmxApiSettings.Channel.AUDIO, input.providerConsent(), json); }
		else if (LocalAsrSettings.VERSION.equals(version)) { enabled(version); local.requireConsent(input.localPolicyId()); }
		var original = lockedOriginal(owner, asset);
		if (original.version() != input.assetVersion()) throw AppException.conflict();
		var media = ready(owner, asset);
		if (mapper.active(owner, asset) != 0) throw conflict("PARSING_IN_PROGRESS", "这份素材已有解析任务，请等待、刷新或先取消该任务。");
		return newRun(owner, candidate, candidate, null, original, media, input.scenario(), version, quote(media, version));
	}

	public View retry(@NotNull UUID owner, @NotNull UUID id, @NotNull UUID key, @NotNull @Valid JobModels.VersionInput input) {
		var nonce = UUID.randomUUID();
		var previous = reserve(owner, "RETRY_MATERIAL_PARSE", key, new RetryCommand(id, input), nonce);
		if (!nonce.equals(previous)) return get(owner, previous);
		var row = owned(owner, id);
		enabled(row.processorVersion());
		var original = lockedOriginal(owner, row.assetId());
		var current = jobs.lockForProjection(owner, row.jobId());
		if (current.version() != input.version()) throw AppException.conflict();
		var view = view(row);
		if (!view.canRetry()) throw conflict("PARSING_NOT_RETRYABLE", "当前任务不能重试，或共享次数/额度已用尽。");
		if (!json.readValue(row.quoteJson(), UsageModels.Quote.class).equals(quote(ready(owner, row.assetId()), row.processorVersion()))) {
			throw conflict("PROVIDER_POLICY_CHANGED", "当前服务配置或报价已变更；旧任务不能按新配置继续扣费。");
		}
		View result;
		if (current.failedDispatch() != null) {
			jobs.retryDispatch(owner, current.id(), current.failedDispatch().id(), current.version());
			result = get(owner, id);
		} else {
			if (mapper.active(owner, row.assetId()) != 0) throw conflict("PARSING_IN_PROGRESS", "这份素材已有新的解析任务。");
			result = newRun(owner, nonce, row.rootId(), id, original, ready(owner, row.assetId()), row.scenario(), row.processorVersion(),
				json.readValue(row.quoteJson(), UsageModels.Quote.class));
		}
		if (idempotency.bindReservedResult(owner, "RETRY_MATERIAL_PARSE", key, nonce, result.id()) != 1) throw AppException.conflict();
		return result;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, noRollbackFor = AppException.class)
	public View get(@NotNull UUID owner, @NotNull UUID id) {
		var row = owned(owner, id);
		readable(owner, row.assetId());
		return view(row);
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Page<View> list(@NotNull UUID owner, @NotNull UUID asset, String cursor, @Min(1) @Max(50) int limit) {
		readable(owner, asset);
		var page = ListQuery.page(mapper.list(owner, asset, PageCursor.decode(cursor), limit + 1), limit,
			row -> new PageCursor(row.createdAt(), row.id()));
		return new Page<>(page.items().stream().map(this::view).toList(), page.nextCursor());
	}

	public Prepared prepare(@NotNull JobModels.Lease lease) {
		var row = forLease(lease);
		try { enabled(row.processorVersion()); }
		catch (AppException disabled) { throw new ParsingFailure(Problem.PROVIDER_DISABLED); }
		var original = assetMapper.lock(row.ownerId(), row.assetId());
		if (original == null || original.deleteRequestedAt() != null || !jobs.renew(lease)) {
			throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		}
		var media = ready(row.ownerId(), row.assetId());
		var input = json.readValue(jobMapper.input(row.ownerId(), lease.event().inputSnapshotId()).content(), Input.class);
		if (!input.equals(new Input(row.id(), row.assetId(), row.rootId(), row.sourceSha256(), row.scenario()))
				|| row.sourceVersion() != original.version()
				|| !row.sourceSha256().equals(original.sha256())
				|| !media.equals(json.readValue(row.mediaJson(), AssetModels.Media.class))) throw new IllegalStateException("Parsing source binding changed");
		var quote = json.readValue(row.quoteJson(), UsageModels.Quote.class);
		UsageBudgetRules.reserve(quote);
		try {
			var current = DemoProvider.VERSION.equals(row.processorVersion()) ? provider.quote(media) : provider.quote(media, row.processorVersion());
			if (!quote.equals(current)) throw new ParsingFailure(Problem.PRICE_UNKNOWN);
		} catch (ProviderFailure failure) { throw new ParsingFailure(ParsingHandler.problem(failure)); }
		var reservation = usage.reserve(row, quote, lease);
		if (!jobs.renew(lease)) throw new JobWorker.WorkFailure(JobModels.Failure.PERMANENT_FAILURE);
		if (mapper.problem(row.ownerId(), row.id(), null) != 1) throw new IllegalStateException("Missing parse run");
		return new Prepared(new Source(row, media, quote), reservation, lease.event().attempt());
	}

	public void fence(@NotNull JobModels.Lease lease, @NotNull Source source) {
		if (ProviderChoice.parsing(source.row().processorVersion()).protocol()) usage.fenceProtocolUsage();
		var row = forLease(lease);
		var original = assetMapper.lock(row.ownerId(), row.assetId());
		if (!row.id().equals(source.row().id()) || original == null || original.deleteRequestedAt() != null
				|| original.version() != row.sourceVersion() || !row.sourceSha256().equals(original.sha256())
				|| !jobs.renew(lease)) throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE);
	}

	public boolean failure(@NotNull JobModels.Lease lease, @NotNull Problem problem) {
		var row = forLease(lease);
		var original = assetMapper.lock(row.ownerId(), row.assetId());
		if (original == null || original.deleteRequestedAt() != null || !jobs.renew(lease)) return false;
		if (mapper.problem(row.ownerId(), row.id(), problem) != 1) throw new IllegalStateException("Missing parse run");
		return true;
	}

	private View newRun(UUID owner, UUID id, UUID root, UUID previous, AssetModels.Row original,
			AssetModels.Media media, Scenario scenario, String version, UsageModels.Quote quote) {
		UsageBudgetRules.reserve(quote);
		var input = json.writeValueAsString(new Input(id, original.id(), root, original.sha256(), scenario));
		var job = jobs.submit(owner, id, new JobModels.Spec(STEP, version, input, List.of(STEP),
			LocalAsrSettings.VERSION.equals(version) ? 1 : 3));
		mapper.insert(new Row(id, owner, original.id(), root, previous, job.id(), original.version(), original.sha256(),
			json.writeValueAsString(media), scenario, version, json.writeValueAsString(quote), null, jobMapper.now()));
		return get(owner, id);
	}

	private View view(Row row) {
		var job = jobs.get(row.ownerId(), row.jobId());
		var quote = json.readValue(row.quoteJson(), UsageModels.Quote.class);
		var summary = usage.summary(row.ownerId(), row.rootId(), quote);
		Problem problem = !job.inputAvailable() ? Problem.INPUT_UNAVAILABLE
			: job.failedDispatch() != null ? Problem.DISPATCH_FAILED : row.problem();
		Result result = null;
		if (job.inputAvailable() && job.state() == JobModels.JobState.COMPLETED) {
			if (!STEP.equals(job.operation()) || !row.processorVersion().equals(job.processorVersion())
					|| job.steps().size() != 1 || !STEP.equals(job.steps().getFirst().name())
					|| job.steps().getFirst().state() != JobModels.StepState.COMPLETED) throw new IllegalStateException("Invalid parsing job");
			var step = jobMapper.steps(row.ownerId(), row.jobId()).getFirst();
			result = json.readValue(step.resultJson(), Result.class);
			var charge = result.reservationId() == null ? null : usageMapper.row(row.ownerId(), result.reservationId());
			if (!row.id().equals(result.parseId()) || !row.assetId().equals(result.assetId())
					|| !row.sourceSha256().equals(result.sourceSha256()) || !row.processorVersion().equals(result.processorVersion())
					|| result.simulated() != quote.simulated() || charge == null || !row.id().equals(charge.parseId())
					|| !row.jobId().equals(charge.jobId()) || !step.id().equals(charge.stepId()) || step.generation() != charge.generation()
					|| !quote.currency().equals(charge.currency()) || !quote.priceVersion().equals(charge.priceVersion())
					|| !Objects.equals(quote.unitPriceMicros(), charge.unitPriceMicros()) || quote.maximumUnits() != charge.maximumUnits()
					|| !publishable(charge, row.processorVersion())) {
				throw new IllegalStateException("Invalid parsing checkpoint or usage binding");
			}
			if (LocalAsrSettings.VERSION.equals(row.processorVersion())) {
				LocalAsrProvider.validateRecognition(result.localRecognition(), quote, json);
				TranscriptAssembler.validateLocalAudio(json.readValue(row.mediaJson(), AssetModels.Media.class), result.segments());
			} else if (result.localRecognition() != null) throw new IllegalStateException("Unexpected local ASR provenance");
			else if (ProviderChoice.parsing(row.processorVersion()).protocol()) TranscriptAssembler.validateUnlocated(result.segments());
			else TranscriptAssembler.validateSegments(json.readValue(row.mediaJson(), AssetModels.Media.class), result.segments());
			problem = null;
		} else if (job.state() == JobModels.JobState.FAILED && problem == null) problem = Problem.EXECUTION_FAILED;
		var retry = job.inputAvailable() && mapper.successors(row.ownerId(), row.id()) == 0
			&& (job.failedDispatch() != null || mapper.active(row.ownerId(), row.assetId()) == 0)
			&& (job.failedDispatch() != null || job.state() == JobModels.JobState.CANCELLED
				|| (job.state() == JobModels.JobState.FAILED && (problem == Problem.RATE_LIMITED
					|| problem == Problem.TIMEOUT_UNKNOWN || problem == Problem.EXECUTION_FAILED)))
			&& summary.calls() < summary.callLimit()
			&& summary.remainingMicros() >= UsageBudgetRules.reserve(json.readValue(row.quoteJson(), UsageModels.Quote.class));
		return new View(row.id(), row.assetId(), row.rootId(), row.previousId(), row.sourceVersion(), row.sourceSha256(),
			row.processorVersion(), quote.simulated(), row.scenario(), row.createdAt(), job, problem, result, summary, retry);
	}

	private Row forLease(JobModels.Lease lease) {
		var job = jobMapper.workerJob(lease.event().jobId());
		if (job == null || !STEP.equals(job.operation()) || !STEP.equals(lease.stepName())) throw new IllegalStateException("Invalid parsing lease");
		var row = mapper.byJob(job.ownerId(), job.id());
		if (row == null) throw new IllegalStateException("Missing parsing job association");
		return row;
	}
	private Row owned(UUID owner, UUID id) {
		var row = mapper.row(owner, id); if (row == null) throw AppException.notFound(); return row;
	}
	private AssetModels.Row lockedOriginal(UUID owner, UUID id) {
		var row = assetMapper.lock(owner, id);
		if (row == null || row.deleteRequestedAt() != null) throw AppException.notFound();
		return row;
	}
	private void readable(UUID owner, UUID asset) {
		var row = assetMapper.row(owner, asset);
		if (row == null || row.deleteRequestedAt() != null) throw AppException.notFound();
	}
	private AssetModels.Media ready(UUID owner, UUID asset) {
		var view = assets.get(owner, asset);
		if (view.state() != AssetModels.State.READY || view.media() == null) {
			throw conflict("SOURCE_NOT_READY", "原件尚未通过核验，不能启动解析。");
		}
		return view.media();
	}
	private UUID reserve(UUID owner, String operation, UUID key, Object input, UUID candidate) {
		var hash = RequestHash.of(json, input);
		idempotency.reserve(owner, operation, key, hash, candidate, jobMapper.now());
		var previous = idempotency.replay(owner, operation, key);
		if (!Objects.equals(previous.requestHash(), hash)) throw conflict("IDEMPOTENCY_CONFLICT", "同一提交编号不能用于不同内容。");
		return previous.resultId();
	}
	private void enabled(String version) {
		var provider = ProviderChoice.parsing(version);
		if (provider == ProviderChoice.LOCAL_ASR) {
			if (!local.ready()) throw new AppException(HttpStatus.SERVICE_UNAVAILABLE, "LOCAL_ASR_DISABLED",
				"本机语音识别未就绪；需要已配置的 macOS 识别器及已安装中文资产，不会下载或回退外部服务。");
		} else if (provider.protocol()) {
			usage.requireProtocolUsage();
			if (!(provider == ProviderChoice.OPENAI ? openai.enabled() : dmx.ready(DmxApiSettings.Channel.AUDIO))) {
				throw new AppException(HttpStatus.SERVICE_UNAVAILABLE, "REAL_PROVIDER_DISABLED",
					"所选协议通道未启用或真实计费契约尚未确认；不会读取密钥、发送请求或退回模拟结果。");
			}
		} else if (!settings.demoEnabled()) {
			throw new AppException(HttpStatus.SERVICE_UNAVAILABLE, "DEMO_PARSING_DISABLED", "当前服务未启用模拟解析；不会改用外部服务。");
		}
	}
	private UsageModels.Quote quote(AssetModels.Media media, String version) {
		try { return DemoProvider.VERSION.equals(version) ? provider.quote(media) : provider.quote(media, version); }
		catch (ProviderFailure rejected) {
			throw new AppException(HttpStatus.UNPROCESSABLE_ENTITY, "PROVIDER_" + rejected.problem().name(),
				LocalAsrSettings.VERSION.equals(version)
					? "本机识别暂只接受 2 MiB 内、60 秒内的单声道 16 kHz 16 位 PCM WAV；请检查本机识别器配置。"
					: "当前协议配置无法处理该原件：请检查支持格式、大小和明确的报价/预算上限。");
		}
	}
	static boolean publishable(UsageModels.Reservation charge, String version) {
		return charge.state() == UsageModels.State.SETTLED && charge.problem() == null
			|| ProviderChoice.parsing(version).protocol() && ProviderChoice.parsing(version).currency().equals(charge.currency())
				&& charge.state() == UsageModels.State.UNKNOWN && charge.problem() == Problem.USAGE_UNAVAILABLE;
	}
	private static AppException conflict(String code, String message) { return new AppException(HttpStatus.CONFLICT, code, message); }
}
