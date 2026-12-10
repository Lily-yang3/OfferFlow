package dev.offerflow.agents;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.agents.AgentModels.*;
import dev.offerflow.assets.*;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.evidence.EvidenceModels;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.*;
import dev.offerflow.plans.*;
import dev.offerflow.providers.*;
import dev.offerflow.recovery.RecoveryJournal;
import static dev.offerflow.providers.OpenAiFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

/** Real HTTP, MySQL and original storage with in-process production handlers and an owned protocol server. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"offerflow.agents.demo-enabled=true", "offerflow.parsing.demo-enabled=true", "offerflow.assets.enabled=true",
	"spring.datasource.username=${OFFERFLOW_DB_USER}"})
@ActiveProfiles("integration")
@Import(OpenAiPipelineIT.Protocol.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OpenAiPipelineIT extends AgentIntegrationSupport {
	@TestConfiguration(proxyBeanMethods = false)
	static class Protocol {
		@Bean(destroyMethod = "close") OpenAiFixture protocolFixture() throws Exception { return new OpenAiFixture(); }
		@Bean @Primary OpenAiSettings protocolSettings(OpenAiFixture fixture) { return fixture.settings(); }
		@Bean @Primary DmxApiSettings dmxSettings(OpenAiFixture fixture) { return fixture.dmxSettings(); }
		@Bean(destroyMethod = "close") LocalAsrFixture nativeFixture() throws Exception {
			return new LocalAsrFixture(Path.of(Objects.requireNonNull(System.getenv("OFFERFLOW_PROTOCOL_OUTPUT"))).resolve("native-fixture"));
		}
		@Bean @Primary LocalAsrProvider nativeBoundaryProvider(LocalAsrFixture fixture, OriginalInputs originals,
				tools.jackson.databind.json.JsonMapper json) { return fixture.provider(originals, json); }
	}
	@Autowired OpenAiFixture stub;
	@Autowired OpenAiSettings openai;
	@Autowired OpenAiReview protocol;
	@Autowired DmxApiSettings dmx;
	@Autowired DmxApiReview dmxProtocol;
	@Autowired LocalAsrProvider localAsr;
	@Autowired LocalAsrFixture nativeFixture;
	@Autowired ParsingMapper parsingMapper;
	@Autowired ProviderAdapter providers;
	@Autowired IdempotencyMapper idempotency;
	@Autowired AnalysisEvents events;
	@Autowired dev.offerflow.calendar.CalendarService calendar;
	@Autowired AssetHandlers assetHandlers;
	@Autowired AssetSettings storage;
	@Autowired S3Client s3;

	@BeforeEach void protocolBoundary() {
		var nonce = Objects.requireNonNull(System.getenv("OFFERFLOW_PROTOCOL_NONCE"));
		assertThat(nonce).matches("[a-f0-9]{12}");
		assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("offerflow_agent_core_" + nonce);
		assertThat(storage.bucket()).isEqualTo("offerflow-protocol-" + nonce);
		var expectedEndpoint = java.net.URI.create(Objects.requireNonNull(System.getenv("OFFERFLOW_PROTOCOL_S3_ENDPOINT")));
		assertThat(expectedEndpoint.getScheme()).isEqualTo("http");
		assertThat(expectedEndpoint.getHost()).isEqualTo("127.0.0.1");
		assertThat(expectedEndpoint.getPort()).isBetween(1024, 65535);
		assertThat(storage.endpoint()).isEqualTo(expectedEndpoint);
		assertThat(storage.spoolDirectory()).startsWith(Path.of(System.getenv("OFFERFLOW_PROTOCOL_OUTPUT")));
		assertThat(openai.mode()).isEqualTo(OpenAiSettings.Mode.LOOPBACK);
		assertThat(dmx.mode()).isEqualTo(OpenAiSettings.Mode.LOOPBACK);
		stub.reset();
		nativeFixture.reset();
		parseReplies("synthetic protocol text", 6L);
	}

	@Override @AfterEach void cleanOwnedRows() {
		super.cleanOwnedRows();
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'openai-loopback:global:%'");
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'dmxapi-loopback:global:%'");
		db.update("DELETE FROM usage_budgets WHERE owner_id IS NULL AND budget_key LIKE 'apple-local-asr:global:%'");
		stub.assertHealthy();
	}

	@Test void localNativeBoundaryUsesVerifiedOriginalsZeroSupplierAccountingAndAnImmutableEvidenceImport() throws Exception {
		var capability = json.readTree(alice.get("/api/parsing/capabilities").body()).path("local_asr");
		assertThat(capability.path("enabled").asBoolean()).isTrue();
		var image = upload(AssetModels.Format.PNG);
		var rejected = alice.write("/api/assets/" + image.id() + "/parses", localInput(image), UUID.randomUUID());
		status(rejected, 422);
		assertThat(nativeFixture.invocations()).isEmpty();
		var asset = upload(AssetModels.Format.WAV, LocalAsrFixture.wav());
		status(alice.write("/api/assets/" + asset.id() + "/parses", new ParsingModels.Create(asset.version(),
			ParsingModels.Scenario.SUCCESS, null, ProviderChoice.LOCAL_ASR, true, null, "local-" + "0".repeat(40)),
			UUID.randomUUID()), 409);
		assertThat(nativeFixture.invocations()).isEmpty();
		var key = UUID.randomUUID();
		var input = localInput(asset);
		var queued = decode(alice.write("/api/assets/" + asset.id() + "/parses", input, key), 201, ParsingModels.View.class);
		assertThat(queued.job().steps().getFirst().maxAttempts()).isEqualTo(1);
		var done = processParse(queued);
		assertThat(done.job().state()).isEqualTo(JobModels.JobState.COMPLETED);
		assertThat(done.simulated()).isFalse();
		assertThat(done.result().segments()).singleElement().satisfies(segment -> {
			assertThat(segment.text()).contains("synthetic native-boundary");
			assertThat(segment.startMillis()).isZero(); assertThat(segment.endMillis()).isEqualTo(500);
		});
		assertThat(done.result().localRecognition().executableSha256()).isEqualTo(nativeFixture.settings.executableSha256());
		assertThat(done.result().localRecognition().modelRevision()).isNull();
		assertThat(done.usage()).isEqualTo(new UsageModels.Summary(LocalAsrSettings.CURRENCY, 0, 0, 0, 0, 1, 6, 0));
		assertThat(usageMapper.row(alice.id, done.result().reservationId()).state()).isEqualTo(UsageModels.State.SETTLED);
		var importKey = UUID.randomUUID();
		var importInput = new EvidenceModels.Import(done.id(), asset.version(), done.job().version(), 0L, null, true);
		var document = decode(alice.write("/api/assets/" + asset.id() + "/evidence", importInput, importKey), 201, EvidenceModels.Document.class);
		assertThat(document.revision().simulated()).isFalse();
		assertThat(document.revision().processorVersion()).isEqualTo(LocalAsrSettings.VERSION);
		assertThat(document.revision().sourceSha256()).isEqualTo(asset.media().sha256());
		assertThat(document.items().getFirst().locator().reason()).isEqualTo("LOCAL_ASR_UNVERIFIED_TIMING");
		var before = counts(); var accounting = budgetRows();
		assertThat(decode(alice.write("/api/assets/" + asset.id() + "/parses", input, key), 201, ParsingModels.View.class)).isEqualTo(done);
		assertThat(decode(alice.write("/api/assets/" + asset.id() + "/evidence", importInput, importKey), 201,
			EvidenceModels.Document.class).revision().id()).isEqualTo(document.revision().id());
		assertThat(counts()).isEqualTo(before); assertThat(budgetRows()).isEqualTo(accounting);
		status(bob.get("/api/parses/" + done.id()), 404);
		status(bob.get("/api/assets/" + asset.id() + "/evidence"), 404);
		assertThatThrownBy(() -> db.update("UPDATE evidence_revisions SET simulated=TRUE WHERE id=?", document.revision().id().toString()))
			.hasMessageContaining("ck_evidence_revision_origin");
		assertThatThrownBy(() -> db.update("UPDATE usage_reservations SET unit_price_micros=1,reserved_micros=1 WHERE id=?",
			done.result().reservationId().toString())).hasMessageContaining("ck_usage_quote");
		assertThat(nativeFixture.invocations()).containsExactly(new LocalAsrFixture.Invocation(asset.media().sha256(), asset.media().bytes()));
		assertThat(stub.requests()).isEmpty(); noFormalWrites();
		record("local-native-boundary", Map.of("execution_kind", "controlled_native_output_fixture_not_asr",
			"asset", asset, "parse", done, "evidence", document, "native_boundary_invocations", nativeFixture.invocations()));
	}

	@Test void localNativeTimeoutStopsOneJobAttemptWithoutUnknownMoneyOrAutomaticRecognitionReplay() throws Exception {
		var asset = upload(AssetModels.Format.WAV, LocalAsrFixture.wav());
		nativeFixture.fail(new ProviderFailure(ProviderFailure.Problem.TIMEOUT_UNKNOWN));
		var key = UUID.randomUUID();
		var queued = decode(alice.write("/api/assets/" + asset.id() + "/parses", localInput(asset), key), 201, ParsingModels.View.class);
		var event = jobMapper.envelope(queued.job().dispatches().getFirst().id());
		var done = processParse(queued);
		assertThat(done.job().state()).isEqualTo(JobModels.JobState.FAILED);
		assertThat(done.problem()).isEqualTo(ParsingModels.Problem.TIMEOUT_UNKNOWN);
		assertThat(done.result()).isNull();
		assertThat(done.job().steps().getFirst().attempt()).isEqualTo(1);
		assertThat(done.job().steps().getFirst().maxAttempts()).isEqualTo(1);
		assertThat(done.usage()).isEqualTo(new UsageModels.Summary(LocalAsrSettings.CURRENCY, 0, 0, 0, 0, 1, 6, 0));
		var rows = db.queryForList("SELECT state,actual_units,settled_micros,reserved_micros FROM usage_reservations WHERE parse_id=?", done.id().toString());
		assertThat(rows).singleElement().satisfies(row -> {
			assertThat(row.get("state")).isEqualTo("SETTLED");
			assertThat(((Number) row.get("settled_micros")).longValue()).isZero();
		});
		new JobWorker(jobs, Map.of(ParsingService.STEP, parsingHandler), UUID.randomUUID(), json).process(event);
		assertThat(decode(alice.write("/api/assets/" + asset.id() + "/parses", localInput(asset), key), 201, ParsingModels.View.class)).isEqualTo(done);
		assertThat(nativeFixture.invocations()).hasSize(1);
		assertThat(stub.requests()).isEmpty(); noFormalWrites();
		record("local-native-timeout", Map.of("execution_kind", "controlled_native_output_fixture_not_asr",
			"parse", done, "usage", rows, "native_boundary_invocations", nativeFixture.invocations()));
	}

	private ParsingModels.Create localInput(AssetModels.View asset) {
		return new ParsingModels.Create(asset.version(), ParsingModels.Scenario.SUCCESS, null, ProviderChoice.LOCAL_ASR,
			true, null, localAsr.capability().policyId());
	}

	@Test void dmxAudioAndBusinessDecisionsReachAnOwnedCnyDraftWithoutRepeatingCompletedCheckpoints() throws Exception {
		var capability = alice.get("/api/agents/capabilities");
		status(capability, 200);
		assertThat(json.readTree(capability.body()).path("spring_ai_integrated").booleanValue()).isTrue();
		assertThat(json.readTree(capability.body()).path("dmxapi").path("mode").asString()).isEqualTo("LOOPBACK");
		var asset = upload(AssetModels.Format.WAV);
		stub.respond(request -> Reply.json(Map.of("text", "synthetic DMX audio text")));
		var parsed = parse(asset, UUID.randomUUID(), ProviderChoice.DMXAPI);
		assertThat(parsed.usage().currency()).isEqualTo("CNY");
		assertThat(parsed.usage().unknownMicros()).isEqualTo(12345);
		assertThat(parsed.usage().settledMicros()).isZero();
		assertThat(stub.requests()).singleElement().satisfies(request -> assertThat(request.path()).isEqualTo("/v1/audio/transcriptions"));
		var document = adopt(asset, parsed);
		assertThat(document.revision().processorVersion()).isEqualTo(DmxApiSettings.PARSE_VERSION);
		assertThat(document.revision().simulated()).isTrue();
		var audioRequests = stub.requests();
		stub.reset(); dmxReviewReplies(document);
		var key = UUID.randomUUID();
		var queued = createReview(asset, document.revision().id(), key, ProviderChoice.DMXAPI);
		var failed = worker(lease -> {
			handler.execute(lease);
			throw new JobWorker.WorkFailure(JobModels.Failure.TRANSIENT_FAILURE);
		}).process(event(queued));
		assertThat(failed.persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var retained = mapper.actions(alice.id, queued.id());
		assertThat(retained).filteredOn(action -> action.kind() == Kind.MODEL).hasSize(5);
		assertThat(retained).filteredOn(action -> action.kind() == Kind.TOOL).extracting(Action::name)
			.containsExactly("get_case_context", "search_evidence", "get_evidence_detail", "propose_slots");
		assertThat(retained.getLast().providerStateJson()).contains("dmxapi-chat-decision-v1", "synthetic-completion");
		var before = agents.get(alice.id, queued.id());
		assertThat(before.state()).isEqualTo(State.RETRY_WAIT);
		due(queued.job().id());
		var done = execute(before);
		assertThat(done.state()).isEqualTo(State.COMPLETED);
		assertThat(done.usage().currency()).isEqualTo("CNY");
		assertThat(done.usage().calls()).isEqualTo(5);
		assertThat(done.usage().settledMicros()).isEqualTo(375);
		assertThat(done.job().steps().getFirst().attempt()).isEqualTo(2);
		assertThat(mapper.actions(alice.id, done.id())).isEqualTo(retained);
		assertThat(stub.requests()).hasSize(5).allSatisfy(request -> {
			assertThat(request.path()).isEqualTo("/v1/chat/completions");
			assertThat(request.json().has("tools")).isFalse();
			assertThat(request.json().has("response_format")).isFalse();
			assertThat(new String(request.body(), StandardCharsets.UTF_8)).doesNotContain("image_url", "file_data", "data:audio");
		});
		var beforeReplay = counts(); var accounting = budgetRows();
		assertThat(parsed(alice.write("/api/analyses", reviewInput(asset, document.revision().id(), ProviderChoice.DMXAPI), key), 202))
			.isEqualTo(done);
		assertThat(counts()).isEqualTo(beforeReplay); assertThat(budgetRows()).isEqualTo(accounting);
		status(bob.get("/api/analyses/" + done.id()), 404);
		assertThat(new String(alice.get("/api/analyses/" + done.id() + "/actions/" + retained.getLast().id()).body(), StandardCharsets.UTF_8))
			.doesNotContain("dmxapi-chat-decision-v1", "provider_state", "synthetic-completion");
		var proposal = done.actions().stream().filter(action -> "propose_slots".equals(action.name())).findFirst().orElseThrow();
		var draft = decode(alice.write("/api/plans", new PlanModels.Create(done.id(), done.version(), done.input().id(),
			proposal.id(), calendar.settings(alice.id).revision(), null, true), UUID.randomUUID()), 201, PlanModels.View.class);
		assertThat(draft.assumptions()).anyMatch(value -> value.contains("DMXAPI_PROTOCOL_LOOPBACK"));
		assertThat(draft.analysisId()).isEqualTo(done.id());
		assertThat(draft.binding().inputId()).isEqualTo(done.input().id());
		assertThat(draft.simulated()).isTrue();
		assertThat(stub.requests()).hasSize(5);
		noFormalWrites();
		record("dmx-pipeline", Map.of("asset", asset, "parse", parsed, "evidence", document, "before_retry", before,
			"after_retry", done, "draft", draft, "checkpoints", retained, "audio_requests", audioRequests, "chat_requests", stub.requests()));
	}

	@ParameterizedTest @EnumSource(OpenAiSettings.Mode.class)
	void dmxRestoredAccountingSurvivesModeAndCurrencyChangesButAllowsCompletedIntentReads(OpenAiSettings.Mode mode) throws Exception {
		var asset = upload(AssetModels.Format.WAV);
		var parseKey = UUID.randomUUID();
		stub.respond(request -> Reply.json(Map.of("text", "synthetic DMX retained text")));
		var parsed = parse(asset, parseKey, ProviderChoice.DMXAPI);
		var document = adopt(asset, parsed);
		dmxReviewReplies(document);
		var key = UUID.randomUUID();
		var done = execute(createReview(asset, document.revision().id(), key, ProviderChoice.DMXAPI));
		assertThat(done.state()).isEqualTo(State.COMPLETED);
		var journal = mock(RecoveryJournal.class);
		when(journal.usageReconciliationRequired()).thenReturn(true);
		var limited = new UsageBudgetService(usageMapper, jobMapper, mock(LocalUsageProcess.class), journal);
		var settings = (ObjectNode) json.valueToTree(dmx);
		settings.put("mode", mode.name()).put("keychain_read_approved", true);
		if (mode == OpenAiSettings.Mode.EXTERNAL) settings.put("endpoint", "https://www.dmxapi.cn/v1");
		var changed = json.treeToValue(settings, DmxApiSettings.class);
		changed.validate();
		var before = counts(); var budgets = budgetRows(); var requests = stub.requests().size();
		for (var date : List.of("2026-12-04T23:59:59Z", "2026-12-05T00:00:01Z")) {
			var clock = mock(JobMapper.class, delegatesTo(jobMapper));
			doReturn(java.time.Instant.parse(date)).when(clock).now();
			var parseService = alternateParsing(openai, limited, clock, changed);
			var agentService = alternateAgent(openai, limited, clock, changed);
			assertThat(agentService.capabilities().dmxapi().enabled()).isFalse();
			assertThat(parseService.capabilities().dmxapi().enabled()).isFalse();
			for (var choice : List.of(ProviderChoice.OPENAI, ProviderChoice.DMXAPI)) {
				code(() -> transaction(() -> parseService.create(alice.id, asset.id(), UUID.randomUUID(), parseInput(asset, choice))),
					UsageBudgetService.RECONCILIATION_REQUIRED);
				code(() -> transaction(() -> agentService.create(alice.id, UUID.randomUUID(), reviewInput(asset, document.revision().id(), choice))),
					UsageBudgetService.RECONCILIATION_REQUIRED);
			}
			assertThat(transaction(() -> parseService.create(alice.id, asset.id(), parseKey, parseInput(asset, ProviderChoice.DMXAPI)))).isEqualTo(parsed);
			assertThat(transaction(() -> agentService.create(alice.id, key, reviewInput(asset, document.revision().id(), ProviderChoice.DMXAPI)))).isEqualTo(done);
			assertThat(counts()).isEqualTo(before); assertThat(budgetRows()).isEqualTo(budgets);
			assertThat(stub.requests()).hasSize(requests);
		}
		record("dmx-restored-" + mode, Map.of("mode", mode, "before_after_counts", before, "before_after_budgets", budgets,
			"requests_before_after", requests, "retained_parse", parsed, "retained_review", done,
			"boundary", "Application-service gate injection in real transactions; no external client or credential process. Managed recovery is a separate run."));
	}

	@Test void dmxWorkerStartAndSendFenceHonorRestoredAccountingBeforeAnyNewTransport() throws Exception {
		var asset = upload(AssetModels.Format.WAV);
		var queued = createReview(asset, null, UUID.randomUUID(), ProviderChoice.DMXAPI);
		var lease = claim(queued);
		var journal = mock(RecoveryJournal.class);
		when(journal.usageReconciliationRequired()).thenReturn(true);
		var limited = new UsageBudgetService(usageMapper, jobMapper, mock(LocalUsageProcess.class), journal);
		var guarded = alternateAgent(openai, limited, jobMapper);
		try {
			code(() -> transaction(() -> { guarded.start(lease); return true; }), UsageBudgetService.RECONCILIATION_REQUIRED);
			assertThat(recovery.slots(alice.id).slots()).isEmpty();
			agents.start(lease);
			var prepared = agents.prepare(lease, null, null);
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() ->
				transaction(() -> { guarded.fence(lease); return true; }))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED));
			transaction(() -> { limited.settle(prepared.reservation(), 0, null); return true; });
			assertThat(stub.requests()).isEmpty();
			assertThat(usage.agentSummary(alice.id, queued.id(), dmx.reviewQuote(json)).settledMicros()).isZero();
			record("dmx-worker-fee-fence", Map.of("reservation", prepared.reservation(), "supplier_requests", 0,
				"boundary", "Injected persistent-ledger status denies start and a prepared send; the known pre-send attempt may settle zero."));
		} finally {
			jobs.cancel(alice.id, queued.job().id(), jobs.get(alice.id, queued.job().id()).version());
			usage.release(lease);
		}
	}

	@Test void cnyAndUsdBudgetsStaySeparateWhileBothCompeteForTheSameOwnerSlots() throws Exception {
		var asset = upload(AssetModels.Format.WAV);
		var cny = createReview(asset, null, UUID.randomUUID(), ProviderChoice.DMXAPI);
		var usd = createReview(asset, null, UUID.randomUUID());
		var demo = agents.create(alice.id, UUID.randomUUID(), new Create(alice.application, alice.interview,
			reviewInput(asset, null).input(), Scenario.SUCCESS, true));
		var a = claim(cny); var b = claim(usd); var c = claim(demo);
		try {
			agents.start(a); agents.start(b);
			var prepared = concurrently(() -> agents.prepare(a, null, null), () -> agents.prepare(b, null, null));
			assertThat(prepared).extracting(item -> item.reservation().currency()).containsExactly("CNY", "USD");
			assertThat(prepared.get(0).reservation().ownerKey()).isNotEqualTo(prepared.get(1).reservation().ownerKey());
			assertThat(prepared.get(0).reservation().ownerKey()).startsWith("dmxapi-loopback:");
			assertThat(prepared.get(1).reservation().ownerKey()).startsWith("openai-loopback:");
			assertThatExceptionOfType(UsageBudgetService.CapacityUnavailable.class).isThrownBy(() -> agents.start(c));
			assertThat(recovery.slots(alice.id).slots()).hasSize(2);
			assertThat(usage.agentSummary(alice.id, demo.id()).calls()).isZero();
			assertThat(stub.requests()).isEmpty();
			for (var item : prepared) usage.settle(item.reservation(), 0, null);
			record("dmx-shared-slots", Map.of("reservations", prepared.stream().map(Prepared::reservation).toList(),
				"owner_slots", recovery.slots(alice.id).slots(), "supplier_requests", 0));
		} finally {
			for (var lease : List.of(a, b, c)) {
				jobs.cancel(alice.id, lease.event().jobId(), jobs.get(alice.id, lease.event().jobId()).version());
				usage.release(lease);
			}
		}
	}

	@ParameterizedTest @EnumSource(OpenAiSettings.Mode.class)
	void restoredFeeGateSurvivesModesAndUtcDatesWhileCompletedIntentsRemainReadOnly(OpenAiSettings.Mode mode) throws Exception {
		var asset = upload(AssetModels.Format.PDF);
		var parseKey = UUID.randomUUID();
		var parsed = parse(asset, parseKey);
		var document = adopt(asset, parsed);
		stub.reset(); reviewReplies(document);
		var reviewKey = UUID.randomUUID();
		var reviewed = execute(createReview(asset, document.revision().id(), reviewKey));
		assertThat(reviewed.state()).isEqualTo(State.COMPLETED);
		var pendingParse = decode(alice.write("/api/assets/" + asset.id() + "/parses", parseInput(asset), UUID.randomUUID()), 201, ParsingModels.View.class);
		jobs.cancel(alice.id, pendingParse.job().id(), pendingParse.job().version());
		var cancelledParse = parsing.get(alice.id, pendingParse.id());
		assertThat(cancelledParse.canRetry()).isTrue();
		var pendingReview = createReview(asset, document.revision().id(), UUID.randomUUID());
		var cancelledReview = agents.cancel(alice.id, pendingReview.id(), new VersionInput(pendingReview.version()));
		assertThat(cancelledReview.canRetry()).isTrue();
		var journal = mock(RecoveryJournal.class);
		when(journal.usageReconciliationRequired()).thenReturn(true);
		var limited = new UsageBudgetService(usageMapper, jobMapper, mock(LocalUsageProcess.class), journal);
		var settings = mode == OpenAiSettings.Mode.EXTERNAL ? external() : openai;
		if (mode == OpenAiSettings.Mode.DISABLED) {
			var disabled = (ObjectNode) json.valueToTree(settings);
			disabled.put("mode", "DISABLED");
			settings = json.treeToValue(disabled, OpenAiSettings.class);
		}
		var currentConsent = mode == OpenAiSettings.Mode.DISABLED ? openai.consent(json) : settings.consent(json);
		var newParse = new ParsingModels.Create(asset.version(), ParsingModels.Scenario.SUCCESS, null,
			ProviderChoice.OPENAI, true, currentConsent);
		var newReview = new Create(alice.application, alice.interview, reviewInput(asset, document.revision().id()).input(),
			Scenario.SUCCESS, null, ProviderChoice.OPENAI, true, currentConsent);
		var before = counts(); var budgets = budgetRows(); var requests = stub.requests().size();
		for (var date : List.of("2026-12-04T23:59:59Z", "2026-12-05T00:00:01Z")) {
			var clock = mock(JobMapper.class, delegatesTo(jobMapper));
			doReturn(java.time.Instant.parse(date)).when(clock).now();
			var parseService = alternateParsing(settings, limited, clock);
			var agentService = alternateAgent(settings, limited, clock);
			assertThat(parseService.capabilities().usageReconciliationRequired()).isTrue();
			assertThat(agentService.capabilities().usageReconciliationRequired()).isTrue();
			assertThat(parseService.capabilities().realProviderEnabled()).isFalse();
			assertThat(agentService.capabilities().realProviderEnabled()).isFalse();
			code(() -> transaction(() -> parseService.create(alice.id, asset.id(), UUID.randomUUID(), newParse)), UsageBudgetService.RECONCILIATION_REQUIRED);
			code(() -> transaction(() -> agentService.create(alice.id, UUID.randomUUID(), newReview)), UsageBudgetService.RECONCILIATION_REQUIRED);
			code(() -> transaction(() -> parseService.retry(alice.id, cancelledParse.id(), UUID.randomUUID(),
				new JobModels.VersionInput(cancelledParse.job().version()))), UsageBudgetService.RECONCILIATION_REQUIRED);
			code(() -> transaction(() -> agentService.retry(alice.id, cancelledReview.id(), UUID.randomUUID(),
				new VersionInput(cancelledReview.version()))), UsageBudgetService.RECONCILIATION_REQUIRED);
			assertThat(transaction(() -> parseService.create(alice.id, asset.id(), parseKey, parseInput(asset)))).isEqualTo(parsed);
			assertThat(transaction(() -> agentService.create(alice.id, reviewKey, reviewInput(asset, document.revision().id()))))
				.isEqualTo(agents.get(alice.id, reviewed.id()));
			assertThat(counts()).isEqualTo(before);
			assertThat(budgetRows()).isEqualTo(budgets);
			assertThat(stub.requests()).hasSize(requests);
		}
		record("restored-admission-" + mode, Map.of("mode", mode, "tested_utc_instants",
			List.of("2026-12-04T23:59:59Z", "2026-12-05T00:00:01Z"), "before_after_counts", before,
			"before_after_budgets", budgets, "native_requests_before_after", requests,
			"completed_parse", parsed, "completed_review", reviewed,
			"boundary", "Trusted-ledger status injected for this application-service regression; actual managed restore and generation persistence are separate evidence. No external transport constructed."));
	}

	@Test void restoredFeeGateRejectsAValidWaitingContinuationBeforeAllocatingInputOrExecution() throws Exception {
		var asset = upload(AssetModels.Format.PDF);
		stub.respond(request -> request.path().endsWith("/input_tokens") ? OpenAiFixture.count(10) :
			text(json.writeValueAsString(new Decision(DecisionKind.WAIT, null, null,
				List.of("REQUIRED_EVIDENCE:" + asset.id()), "Synthetic missing evidence.")), 6L));
		var waiting = execute(createReview(asset, null, UUID.randomUUID()));
		assertThat(waiting.state()).isEqualTo(State.WAITING_INPUT);
		assertThat(waiting.canResume()).isTrue();
		parseReplies("synthetic supplied evidence", 6L);
		var document = adopt(asset, parse(asset, UUID.randomUUID()));
		var request = new Resume(waiting.version(), input(alice, List.of(new Selection(asset.id(), document.revision().id(), true))),
			null, true, openai.consent(json));
		var journal = mock(RecoveryJournal.class);
		when(journal.usageReconciliationRequired()).thenReturn(true);
		var limited = new UsageBudgetService(usageMapper, jobMapper, mock(LocalUsageProcess.class), journal);
		var restricted = alternateAgent(openai, limited, jobMapper);
		var before = counts(); var budgets = budgetRows(); int sent = stub.requests().size();
		code(() -> transaction(() -> restricted.resume(alice.id, waiting.id(), UUID.randomUUID(), request)),
			UsageBudgetService.RECONCILIATION_REQUIRED);
		assertThat(counts()).isEqualTo(before);
		assertThat(budgetRows()).isEqualTo(budgets);
		assertThat(stub.requests()).hasSize(sent);
		record("restored-continuation", Map.of("waiting", waiting, "before_after_counts", before, "before_after_budgets", budgets,
			"requests_before_after", sent, "boundary", "Injected ledger gate, unchanged current policy and newly supplied real synthetic evidence."));
	}

	@ParameterizedTest @EnumSource(value = AssetModels.Format.class, names = {"WAV", "PNG", "PDF"})
	void realOriginalsAndNativeCheckpointsReachAReviewedDraftWithoutRepeatingCompletedActions(AssetModels.Format format) throws Exception {
		var asset = upload(format);
		var original = originalBytes(format);
		var rawText = format == AssetModels.Format.PDF ? "synthetic" + " ".repeat(7991) : "synthetic protocol text";
		parseReplies(rawText, 6L);
		var parsed = parse(asset, UUID.randomUUID());
		var requests = stub.requests();
		assertThat(requests).hasSize(format == AssetModels.Format.WAV ? 1 : 2);
		for (var request : requests) {
			if (format == AssetModels.Format.WAV) {
				assertThat(request.path()).isEqualTo("/v1/audio/transcriptions");
				var multipart = new String(request.body(), StandardCharsets.ISO_8859_1);
				var marker = "Content-Type: audio/wav\r\n\r\n";
				var offset = multipart.indexOf(marker);
				assertThat(offset).isGreaterThanOrEqualTo(0);
				assertThat(Arrays.copyOfRange(request.body(), offset + marker.length(), offset + marker.length() + original.length)).isEqualTo(original);
			} else {
				var file = request.json().path("input").get(0).path("content").get(1);
				var inline = file.path(format == AssetModels.Format.PDF ? "file_data" : "image_url").asString();
				assertThat(Base64.getDecoder().decode(inline.substring(inline.indexOf(',') + 1))).isEqualTo(original);
				assertThat(file.path("type").asString()).isEqualTo(format == AssetModels.Format.PDF ? "input_file" : "input_image");
			}
		}
		assertThat(parsed.usage().settledMicros()).isEqualTo(format == AssetModels.Format.WAV ? 100L : 51L);
		assertThat(parsed.result().segments()).allSatisfy(part -> {
			assertThat(part.startMillis()).isNull(); assertThat(part.endMillis()).isNull(); assertThat(part.page()).isNull();
		});
		assertThat(parsed.result().segments().stream().map(ParsingModels.Segment::text).collect(java.util.stream.Collectors.joining())).isEqualTo(rawText);
		record("original-" + format, Map.of("asset", asset, "parse", parsed, "requests", requests));
		var document = adopt(asset, parsed);
		assertThat(document.revision().checkpointSha256()).isEqualTo(dev.offerflow.common.RequestHash.of(json, parsed.result()));
		assertThat(document.items()).hasSize(1);
		if (format == AssetModels.Format.PDF) {
			assertThat(parsed.result().segments()).hasSize(8);
			assertThat(document.revision().reason()).contains("纯空白分段不生成证据条目");
			assertThat(document.items().getFirst().text()).isEqualTo(rawText.substring(0, 1000));
			var edited = evidence.edit(alice.id, document.items().getFirst().id(), UUID.randomUUID(),
				new EvidenceModels.Edit(document.revision().version(), "synthetic corrected evidence", false, "Synthetic review of whitespace import"));
			assertThat(evidence.revision(alice.id, asset.id(), document.revision().id()).items()).isEqualTo(document.items());
			assertThat(edited.items().getFirst().id()).isEqualTo(document.items().getFirst().id());
			document = edited;
		}
		assertThat(document.revision().processorVersion()).isEqualTo(OpenAiSettings.PARSE_VERSION);
		assertThat(document.revision().simulated()).isTrue();
		stub.reset();
		reviewReplies(document);
		var queued = createReview(asset, document.revision().id(), UUID.randomUUID());
		var failed = worker(lease -> {
			handler.execute(lease);
			throw new JobWorker.WorkFailure(JobModels.Failure.TRANSIENT_FAILURE);
		}).process(event(queued));
		assertThat(failed.persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var retained = mapper.actions(alice.id, queued.id());
		assertThat(retained).filteredOn(action -> action.kind() == Kind.MODEL).hasSize(5);
		assertThat(retained).filteredOn(action -> action.kind() == Kind.TOOL).extracting(Action::name)
			.containsExactly("get_case_context", "search_evidence", "get_evidence_detail", "propose_slots");
		var terminal = retained.getLast();
		assertThat(json.readValue(terminal.responseJson(), Decision.class).kind()).isEqualTo(DecisionKind.REPORT);
		assertThat(terminal.providerStateJson()).contains("synthetic-opaque");
		var before = agents.get(alice.id, queued.id());
		assertThat(before.state()).isEqualTo(State.RETRY_WAIT);
		assertThat(before.report()).isNull();
		int sent = stub.requests().size();
		assertThat(stub.count("/responses")).isEqualTo(5);
		assertThat(stub.count("/responses/input_tokens")).isEqualTo(5);
		due(queued.job().id());
		var done = execute(before);
		assertThat(done.state()).isEqualTo(State.COMPLETED);
		assertThat(done.usage().calls()).isEqualTo(5);
		assertThat(done.usage().settledMicros()).isEqualTo(255);
		assertThat(stub.requests()).hasSize(sent);
		assertThat(mapper.actions(alice.id, done.id())).isEqualTo(retained);
		assertThat(done.job().steps().getFirst().attempt()).isEqualTo(2);
		assertThat(parsed(alice.get("/api/analyses/" + done.id()), 200)).isEqualTo(done);
		assertThat(new String(alice.get("/api/analyses/" + done.id() + "/actions/" + terminal.id()).body(), StandardCharsets.UTF_8))
			.doesNotContain("synthetic-opaque", "provider_state");
		if (format == AssetModels.Format.PNG) {
			for (var request : stub.requests()) {
				var items = request.json().path("input").get(0).path("content");
				var image = items.valueStream().filter(item -> "input_image".equals(item.path("type").asString())).findFirst().orElseThrow();
				var inline = image.path("image_url").asString();
				assertThat(Base64.getDecoder().decode(inline.substring(inline.indexOf(',') + 1))).isEqualTo(original);
			}
		}
		var proposal = done.actions().stream().filter(action -> "propose_slots".equals(action.name())).findFirst().orElseThrow();
		var plan = decode(alice.write("/api/plans", new PlanModels.Create(done.id(), done.version(), done.input().id(),
			proposal.id(), calendar.settings(alice.id).revision(), null, true), UUID.randomUUID()), 201, PlanModels.View.class);
		assertThat(plan.state()).isEqualTo(PlanModels.State.DRAFT);
		assertThat(plan.simulated()).isTrue();
		assertThat(plan.assumptions()).anyMatch(value -> value.contains("OPENAI_PROTOCOL_LOOPBACK"));
		noFormalWrites();
		record("pipeline-" + format, Map.of("asset", asset, "parse", parsed, "evidence", document, "before_retry", before,
			"after_retry", done, "terminal_action", terminal.id(), "requests_before_after_retry", sent, "draft", plan,
			"requests", stub.requests(), "checkpoints", retained));
	}

	@Test void staleLoopbackCreateConsentCannotBecomeExternalAndSavedIntentsReplayTheirOriginalBinding() throws Exception {
		var asset = upload(AssetModels.Format.PDF);
		var parseInput = parseInput(asset);
		var parseKey = UUID.randomUUID();
		var queuedParse = decode(alice.write("/api/assets/" + asset.id() + "/parses", parseInput, parseKey), 201, ParsingModels.View.class);
		var reviewInput = reviewInput(asset, null);
		var reviewKey = UUID.randomUUID();
		var queued = parsed(alice.write("/api/analyses", reviewInput, reviewKey), 202);
		var committed = parsed(alice.get("/api/analyses/" + queued.id()), 200);
		assertThat(committed).usingRecursiveComparison().ignoringFields("eventCursor").isEqualTo(queued);
		assertThat(Long.parseLong(committed.eventCursor())).isGreaterThanOrEqualTo(Long.parseLong(queued.eventCursor()));
		var external = external();
		external.validate();
		var parsing = alternateParsing(external);
		var agent = alternateAgent(external);
		var before = counts();
		var budgets = budgetRows();
		code(() -> transaction(() -> parsing.create(alice.id, asset.id(), UUID.randomUUID(), parseInput)), "PROVIDER_POLICY_CHANGED");
		code(() -> transaction(() -> agent.create(alice.id, UUID.randomUUID(), reviewInput)), "PROVIDER_POLICY_CHANGED");
		assertThat(counts()).isEqualTo(before);
		assertThat(budgetRows()).isEqualTo(budgets);
		assertThat(transaction(() -> parsing.create(alice.id, asset.id(), parseKey, parseInput))).isEqualTo(queuedParse);
		assertThat(transaction(() -> agent.create(alice.id, reviewKey, reviewInput))).isEqualTo(committed);
		assertThat(counts()).isEqualTo(before);
		assertThat(stub.requests()).isEmpty();
		record("policy-create", Map.of("before_after_counts", before, "parse", queuedParse, "analysis", queued, "committed_analysis", committed,
			"acknowledged", openai.consent(json), "current_alternate_policy", external.consent(json),
			"transport", "No external client constructed; alternate application services run in real transactions with the existing local adapter."));
	}

	@Test void resumeRequiresBothTheCurrentConsentAndTheRunsFrozenPolicyWithoutAllocatingRejectedExecutions() throws Exception {
		var asset = upload(AssetModels.Format.PDF);
		stub.respond(request -> request.path().endsWith("/input_tokens") ? OpenAiFixture.count(10) :
			text(json.writeValueAsString(new Decision(DecisionKind.WAIT, null, null,
				List.of("REQUIRED_EVIDENCE:" + asset.id()), "Synthetic missing evidence.")), 6L));
		var waiting = execute(createReview(asset, null, UUID.randomUUID()));
		assertThat(waiting.state()).isEqualTo(State.WAITING_INPUT);
		parseReplies("synthetic supplied evidence", 6L);
		var document = adopt(asset, parse(asset, UUID.randomUUID()));
		var resume = new Resume(waiting.version(), input(alice, List.of(new Selection(asset.id(), document.revision().id(), true))),
			null, true, openai.consent(json));
		var external = alternateAgent(external());
		var before = counts(); int calls = stub.requests().size();
		var budgets = budgetRows();
		code(() -> transaction(() -> external.resume(alice.id, waiting.id(), UUID.randomUUID(), resume)), "PROVIDER_POLICY_CHANGED");
		var changed = changedPrice();
		var changedService = alternateAgent(changed);
		code(() -> transaction(() -> changedService.resume(alice.id, waiting.id(), UUID.randomUUID(),
			new Resume(waiting.version(), resume.input(), null, true, changed.consent(json)))), "PROVIDER_POLICY_CHANGED");
		assertThat(counts()).isEqualTo(before);
		assertThat(budgetRows()).isEqualTo(budgets);
		assertThat(stub.requests()).hasSize(calls);
		var key = UUID.randomUUID();
		var continued = parsed(alice.write("/api/analyses/" + waiting.id() + "/resume", resume, key), 202);
		var committed = parsed(alice.get("/api/analyses/" + waiting.id()), 200);
		assertThat(committed).usingRecursiveComparison().ignoringFields("eventCursor").isEqualTo(continued);
		assertThat(Long.parseLong(committed.eventCursor())).isGreaterThanOrEqualTo(Long.parseLong(continued.eventCursor()));
		var after = counts();
		assertThat(continued.input().revision()).isEqualTo(2);
		assertThat(continued.usage().calls()).isEqualTo(1);
		assertThat(transaction(() -> external.resume(alice.id, waiting.id(), key, resume))).isEqualTo(committed);
		assertThat(counts()).isEqualTo(after);
		assertThat(stub.requests()).hasSize(calls);
		reviewReplies(document);
		var completed = execute(continued);
		assertThat(completed.state()).isEqualTo(State.COMPLETED);
		assertThat(completed.usage().calls()).isEqualTo(6);
		assertThat(mapper.actions(alice.id, completed.id()).getFirst().id()).isEqualTo(waiting.actions().getFirst().id());
		record("policy-resume", Map.of("waiting", waiting, "continued", continued, "committed_continuation", committed, "rejected_before_after", before,
			"saved_replay_before_after", after, "requests_before_resume_execution", calls, "completed", completed));
	}

	@ParameterizedTest @ValueSource(strings = {"free-limit", "missing-usage", "generation-failure"})
	void actualProtocolRoutesDriveZeroOrUnknownLedgerStatesWithoutPretendingTheyAreInvoices(String mode) throws Exception {
		var asset = upload(AssetModels.Format.PNG);
		stub.respond(request -> request.path().endsWith("/input_tokens") ? OpenAiFixture.count(mode.equals("free-limit") ? 16385 : 10)
			: text("{\"text\":\"synthetic response\",\"unrecognized\":false}", null).status(mode.equals("generation-failure") ? 503 : 200));
		var result = parse(asset, UUID.randomUUID());
		var charges = db.queryForList("SELECT currency,state,reserved_micros,settled_micros,problem FROM usage_reservations WHERE owner_id=?", alice.id.toString());
		assertThat(charges).hasSize(1);
		assertThat(result.usage().calls()).isEqualTo(1);
		assertThat(stub.count("/responses/input_tokens")).isEqualTo(1);
		if (mode.equals("free-limit")) {
			assertThat(stub.count("/responses")).isZero();
			assertThat(result.job().state()).isEqualTo(JobModels.JobState.FAILED);
			assertThat(charges.getFirst().get("state")).isEqualTo("SETTLED");
			assertThat(result.usage().settledMicros()).isZero(); assertThat(result.usage().unknownMicros()).isZero();
			assertThat(result.usage().remainingMicros()).isEqualTo(openai.requestBudgetMicros());
		} else {
			assertThat(stub.count("/responses")).isEqualTo(1);
			assertThat(charges.getFirst().get("state")).isEqualTo("UNKNOWN");
			assertThat(result.usage().unknownMicros()).isEqualTo(openai.parseQuote(json, asset.media()).maximumUnits());
			assertThat(result.usage().remainingMicros()).isEqualTo(openai.requestBudgetMicros() - result.usage().unknownMicros());
			if (mode.equals("missing-usage")) assertThat(result.result()).isNotNull();
			else { assertThat(result.result()).isNull(); assertThat(result.job().state()).isEqualTo(JobModels.JobState.RETRY_WAIT); }
		}
		record("ledger-" + mode, Map.of("parse", result, "ledger", charges, "requests", stub.requests()));
	}

	@Test void invalidPrivateCheckpointStateIsRejectedDurablyAndCannotLeaveAStartedAction() throws Exception {
		var asset = upload(AssetModels.Format.PDF);
		stub.respond(request -> request.path().endsWith("/input_tokens") ? OpenAiFixture.count(10)
			: text(json.writeValueAsString(new Decision(DecisionKind.CONTINUE, null, null, null, "Synthetic continuation.")), 6L));
		var queued = createReview(asset, null, UUID.randomUUID());
		var lease = claim(queued);
		try {
			agents.start(lease);
			var prepared = agents.prepare(lease, null, null);
			assertThatExceptionOfType(UncategorizedSQLException.class).isThrownBy(() ->
				db.update("UPDATE agent_actions SET provider_state_json='[]' WHERE id=?", prepared.action().id().toString()))
				.satisfies(failure -> {
					var cause = Objects.requireNonNull(failure.getSQLException());
					assertThat(cause.getErrorCode()).isEqualTo(3819);
					assertThat(cause.getMessage()).contains("ck_agent_provider_state");
				});
			var response = model.request(prepared.context(), new ProviderCall(() -> agents.fence(lease)));
			usage.settle(prepared.reservation(), response.units(), null);
			assertThat(agents.checkpoint(lease, prepared.action().id(), response.content(), "Synthetic invalid state", null, "[]"))
				.isEqualTo(Problem.INVALID_STRUCTURE);
			var rejected = mapper.action(alice.id, prepared.action().id());
			assertThat(rejected.state()).isEqualTo(ActionState.REJECTED);
			assertThat(rejected.responseJson()).isNull(); assertThat(rejected.providerStateJson()).isNull();
			assertThat(mapper.row(alice.id, queued.id()).heldMillis()).isZero();
			jobs.fail(lease, JobModels.Failure.PERMANENT_FAILURE);
			record("invalid-private-checkpoint", Map.of("action", rejected, "usage", usageMapper.row(alice.id, prepared.reservation().id())));
		} finally { usage.release(lease); }
	}

	@Test void changedPricePoliciesShareDailyBudgetsAndDemoAndProtocolShareTheSameExecutionSlots() throws Exception {
		var asset = upload(AssetModels.Format.PDF);
		var original = createReview(asset, null, UUID.randomUUID());
		var revised = changedPrice();
		var alternate = alternateAgent(revised);
		var input = reviewInput(asset, null);
		var changed = transaction(() -> alternate.create(alice.id, UUID.randomUUID(), new Create(alice.application, alice.interview,
			input.input(), Scenario.SUCCESS, null, ProviderChoice.OPENAI, true, revised.consent(json))));
		var demo = agents.create(alice.id, UUID.randomUUID(), new Create(alice.application, alice.interview, input.input(), Scenario.SUCCESS, true));
		var first = claim(original); var second = claim(changed); var third = claim(demo);
		try {
			agents.start(first); transaction(() -> { alternate.start(second); return true; });
			var a = agents.prepare(first, null, null);
			var b = transaction(() -> alternate.prepare(second, null, null));
			assertThat(a.reservation().priceVersion()).isNotEqualTo(b.reservation().priceVersion());
			assertThat(a.reservation().globalKey()).isEqualTo(b.reservation().globalKey());
			assertThat(a.reservation().ownerKey()).isEqualTo(b.reservation().ownerKey());
			var global = usageMapper.lockBudget(a.reservation().globalKey());
			assertThat(global.calls()).isEqualTo(2);
			assertThat(global.heldMicros()).isEqualTo(a.reservation().reservedMicros() + b.reservation().reservedMicros());
			assertThatExceptionOfType(UsageBudgetService.CapacityUnavailable.class).isThrownBy(() -> agents.start(third));
			assertThatExceptionOfType(UsageBudgetService.CapacityUnavailable.class).isThrownBy(() -> agents.prepare(third, null, null));
			assertThat(usage.agentSummary(alice.id, demo.id()).calls()).isZero();
			assertThat(recovery.slots(alice.id).slots()).hasSize(2);
			assertThat(stub.requests()).isEmpty();
			usage.settle(a.reservation(), 0, null); usage.settle(b.reservation(), 0, null);
			record("shared-daily-budget-and-slots", Map.of("first", a.reservation(), "changed_price", b.reservation(),
				"global_before_zero_settlement", global, "supplier_calls", 0));
		} finally {
			for (var lease : List.of(first, second, third)) {
				jobs.cancel(alice.id, lease.event().jobId(), jobs.get(alice.id, lease.event().jobId()).version());
				usage.release(lease);
			}
		}
	}

	@ParameterizedTest @ValueSource(strings = {"cancel", "source-version", "delete"})
	void invalidationAfterSendingPreservesUnknownCostAndNeverPublishesTheLateOriginalText(String invalidation) throws Exception {
		var asset = upload(AssetModels.Format.PNG);
		var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
		stub.respond(request -> {
			if (request.path().endsWith("/input_tokens")) return OpenAiFixture.count(10);
			entered.countDown();
			assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
			return text("{\"text\":\"synthetic late private text\",\"unrecognized\":false}", 6L);
		});
		var queued = decode(alice.write("/api/assets/" + asset.id() + "/parses", parseInput(asset), UUID.randomUUID()), 201, ParsingModels.View.class);
		try (var executor = Executors.newSingleThreadExecutor()) {
			var pending = executor.submit(() -> new JobWorker(jobs, Map.of(ParsingService.STEP, parsingHandler), UUID.randomUUID(), json)
				.process(jobMapper.envelope(queued.job().dispatches().getFirst().id())));
			try {
				assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
				var current = jobs.get(alice.id, queued.job().id());
				AssetModels.View deleting = null;
				if (invalidation.equals("cancel")) {
					status(alice.write("/api/jobs/" + current.id() + "/cancel", new JobModels.VersionInput(current.version()), null), 200);
				} else if (invalidation.equals("source-version")) {
					assertThat(db.update("UPDATE assets SET version=version+1 WHERE owner_id=? AND id=?",
						alice.id.toString(), asset.id().toString())).isEqualTo(1);
				} else deleting = decode(alice.write("/api/assets/" + asset.id() + "/delete",
					new AssetModels.VersionInput(asset.version()), UUID.randomUUID()), 200, AssetModels.View.class);
				pending.get(8, TimeUnit.SECONDS);
				var finished = jobs.get(alice.id, current.id());
				var accounting = usage.summary(alice.id, queued.rootId(), openai.parseQuote(json, asset.media()));
				assertThat(finished.state()).isEqualTo(switch (invalidation) {
					case "cancel" -> JobModels.JobState.CANCELLED;
					case "source-version" -> JobModels.JobState.FAILED;
					case "delete" -> JobModels.JobState.EXPIRED;
					default -> throw new IllegalArgumentException("Unselected invalidation");
				});
				if (invalidation.equals("delete")) assertThat(finished.inputAvailable()).isFalse();
				assertThat(accounting.unknownMicros()).isEqualTo(openai.parseQuote(json, asset.media()).maximumUnits());
				assertThat(jobMapper.steps(alice.id, current.id()).getFirst().resultJson()).isNull();
				assertThat(recovery.slots(alice.id).slots()).isEmpty();
				if (deleting != null) {
					purge(deleting);
					status(alice.get("/api/parses/" + queued.id()), 404);
					assertThat(assets.get(alice.id, asset.id()).deletion().derivedPurged()).isTrue();
				} else assertThat(parsing.get(alice.id, queued.id()).result()).isNull();
				record("late-" + invalidation, Map.of("job", finished, "usage", accounting, "requests", stub.requests(),
					"invalidation", invalidation.equals("source-version") ? "Owned-row version fault injection during an actual protocol send" : invalidation));
			} finally { release.countDown(); }
		}
	}

	@ParameterizedTest @EnumSource(value = ProviderChoice.class, names = {"OPENAI", "DMXAPI"})
	void realDeletionPurgesProtocolPrivateStateAndInvalidatesVersionedEvidenceAndReports(ProviderChoice choice) throws Exception {
		var asset = upload(choice == ProviderChoice.DMXAPI ? AssetModels.Format.WAV : AssetModels.Format.PDF);
		var document = adopt(asset, parse(asset, UUID.randomUUID(), choice));
		if (choice == ProviderChoice.DMXAPI) dmxReviewReplies(document); else reviewReplies(document);
		var done = execute(createReview(asset, document.revision().id(), UUID.randomUUID(), choice));
		assertThat(done.state()).isEqualTo(State.COMPLETED);
		assertThat(mapper.actions(alice.id, done.id()).stream().filter(action -> action.providerStateJson() != null).count()).isEqualTo(5);
		var spent = done.usage().settledMicros();
		var deleting = decode(alice.write("/api/assets/" + asset.id() + "/delete",
			new AssetModels.VersionInput(asset.version()), UUID.randomUUID()), 200, AssetModels.View.class);
		status(alice.get("/api/analyses/" + done.id()), 404);
		status(alice.get("/api/assets/" + asset.id() + "/evidence"), 404);
		purge(deleting);
		var removed = assets.get(alice.id, asset.id());
		assertThat(removed.deletion().originalErased()).isTrue(); assertThat(removed.deletion().derivedPurged()).isTrue();
		assertThat(s3.headObject(request -> request.bucket(storage.bucket()).key(OriginalStore.objectKey(alice.id, asset.id()))).contentLength()).isZero();
		assertThat(db.queryForObject("SELECT COUNT(*) FROM agent_actions WHERE run_id=? AND (request_json IS NOT NULL OR response_json IS NOT NULL OR provider_state_json IS NOT NULL OR summary IS NOT NULL)",
			Integer.class, done.id().toString())).isZero();
		assertThat(usage.agentSummary(alice.id, done.id(), choice == ProviderChoice.DMXAPI ? dmx.reviewQuote(json) : openai.reviewQuote(json)).settledMicros()).isEqualTo(spent);
		noFormalWrites();
		record("deletion-" + choice, Map.of("asset", removed, "retained_usage", spent, "redacted_run", mapper.row(alice.id, done.id())));
	}

	private void purge(AssetModels.View deleting) {
		var worker = new JobWorker(jobs, Map.of("asset.cleanup", assetHandlers::cleanup, AssetService.PURGE_STEP, assetHandlers::purge), UUID.randomUUID(), json);
		for (int index = 0; index < 2; index++) {
			var job = jobs.get(alice.id, deleting.cleanup().id());
			var dispatch = job.dispatches().stream().filter(value -> job.steps().stream().anyMatch(step ->
				step.id().equals(value.stepId()) && step.state() != JobModels.StepState.COMPLETED && value.attempt() == step.attempt() + 1)).findFirst().orElseThrow();
			assertThat(worker.process(jobMapper.envelope(dispatch.id())).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		}
	}
	private byte[] originalBytes(AssetModels.Format format) throws Exception {
		return switch (format) {
			case WAV -> SyntheticAssets.wav();
			case PNG -> SyntheticAssets.image("png", 24, 16);
			case PDF -> SyntheticAssets.pdf(2, false, 1);
			default -> throw new IllegalArgumentException("Unselected fixture format");
		};
	}
	private AssetModels.View upload(AssetModels.Format format) throws Exception {
		return upload(format, originalBytes(format));
	}
	private AssetModels.View upload(AssetModels.Format format, byte[] bytes) throws Exception {
		var fresh = decode(alice.write("/api/assets", new AssetModels.Initialize(alice.application, alice.interview,
			"synthetic-protocol." + format.name().toLowerCase(Locale.ROOT), format.contentType(), format.kind(), bytes.length), UUID.randomUUID()), 201, AssetModels.View.class);
		var stored = decode(alice.send("PUT", "/api/assets/" + fresh.id() + "/content?version=" + fresh.version(), bytes,
			Map.of("Content-Type", "application/octet-stream", "X-CSRF-TOKEN", alice.csrf(), "X-Expected-User", alice.id.toString())), 200, AssetModels.View.class);
		var queued = decode(alice.write("/api/assets/" + fresh.id() + "/complete",
			new AssetModels.VersionInput(stored.version()), UUID.randomUUID()), 200, AssetModels.View.class);
		var worker = new JobWorker(jobs, Map.of("asset.verify", assetHandlers::verify), UUID.randomUUID(), json);
		assertThat(worker.process(jobMapper.envelope(queued.verification().dispatches().getFirst().id())).persistence()).isEqualTo(JobModels.FinishStatus.COMMITTED);
		var ready = decode(alice.get("/api/assets/" + fresh.id()), 200, AssetModels.View.class);
		assertThat(ready.state()).isEqualTo(AssetModels.State.READY);
		assertThat(ready.media().sha256()).isEqualTo(SyntheticAssets.sha256(bytes));
		var downloaded = alice.get("/api/assets/" + fresh.id() + "/original");
		status(downloaded, 200);
		assertThat(downloaded.body()).isEqualTo(bytes);
		return ready;
	}
	private ParsingModels.Create parseInput(AssetModels.View asset) {
		return parseInput(asset, ProviderChoice.OPENAI);
	}
	private ParsingModels.Create parseInput(AssetModels.View asset, ProviderChoice choice) {
		return new ParsingModels.Create(asset.version(), ParsingModels.Scenario.SUCCESS, null, choice, true,
			choice == ProviderChoice.DMXAPI ? dmx.consent(DmxApiSettings.Channel.AUDIO, json) : openai.consent(json));
	}
	private ParsingModels.View parse(AssetModels.View asset, UUID key) throws Exception {
		return parse(asset, key, ProviderChoice.OPENAI);
	}
	private ParsingModels.View parse(AssetModels.View asset, UUID key, ProviderChoice choice) throws Exception {
		return processParse(decode(alice.write("/api/assets/" + asset.id() + "/parses", parseInput(asset, choice), key), 201, ParsingModels.View.class));
	}
	private ParsingModels.View processParse(ParsingModels.View queued) {
		new JobWorker(jobs, Map.of(ParsingService.STEP, parsingHandler), UUID.randomUUID(), json)
			.process(jobMapper.envelope(queued.job().dispatches().getFirst().id()));
		return parsing.get(alice.id, queued.id());
	}
	private EvidenceModels.Document adopt(AssetModels.View asset, ParsingModels.View result) throws Exception {
		return decode(alice.write("/api/assets/" + asset.id() + "/evidence",
			new EvidenceModels.Import(result.id(), asset.version(), result.job().version(), 0L, null, true), UUID.randomUUID()), 201, EvidenceModels.Document.class);
	}
	private Create reviewInput(AssetModels.View asset, UUID revision) {
		return reviewInput(asset, revision, ProviderChoice.OPENAI);
	}
	private Create reviewInput(AssetModels.View asset, UUID revision, ProviderChoice choice) {
		return new Create(alice.application, alice.interview, input(alice, List.of(new Selection(asset.id(), revision, true))),
			Scenario.SUCCESS, null, choice, true, choice == ProviderChoice.DMXAPI ? dmx.consent(DmxApiSettings.Channel.REVIEW, json) : openai.consent(json));
	}
	private View createReview(AssetModels.View asset, UUID revision, UUID key) throws Exception {
		return createReview(asset, revision, key, ProviderChoice.OPENAI);
	}
	private View createReview(AssetModels.View asset, UUID revision, UUID key, ProviderChoice choice) throws Exception {
		return parsed(alice.write("/api/analyses", reviewInput(asset, revision, choice), key), 202);
	}
	private void parseReplies(String content, Long cached) {
		stub.respond(request -> request.path().endsWith("/input_tokens") ? OpenAiFixture.count(10)
			: request.path().endsWith("/transcriptions")
				? OpenAiFixture.Reply.json(Map.of("text", content, "usage", Map.of("type", "duration", "seconds", 1)))
				: text(json.writeValueAsString(Map.of("text", content, "unrecognized", false)), cached));
	}
	private void reviewReplies(EvidenceModels.Document document) {
		var turn = new AtomicInteger();
		stub.respond(request -> {
			if (request.path().endsWith("/input_tokens")) return OpenAiFixture.count(10);
			var index = turn.getAndIncrement();
			var reply = (ObjectNode) body(text("unused", 6L));
			var output = reply.putArray("output");
			output.addObject().put("type", "reasoning").put("id", "rs_" + index)
				.put("encrypted_content", "synthetic-opaque-" + index).putArray("summary");
			var name = switch (index) {
				case 0 -> "get_case_context"; case 1 -> "search_evidence"; case 2 -> "get_evidence_detail"; case 3 -> "propose_slots"; default -> null;
			};
			if (name != null) {
				var arguments = switch (index) {
					case 0 -> Map.of();
					case 1 -> Map.of("query", "synthetic", "per_source", 1);
					case 2 -> Map.of("evidence_id", document.items().getFirst().id(), "revision_id", document.revision().id());
					default -> Map.of("from", FROM, "to", TO, "duration_minutes", 30, "deadline", TO);
				};
				output.addObject().put("type", "function_call").put("call_id", "synthetic_call_" + index)
					.put("name", name).put("arguments", json.writeValueAsString(arguments)).put("status", "completed");
			} else {
				assertThat(index).isEqualTo(4);
				var selected = List.of(new Citation(document.items().getFirst().id(), document.revision().id()));
				var report = new Report(1, OpenAiSettings.REVIEW_VERSION, true,
					List.of(new Statement("Synthetic observation, not a quality finding.", selected)),
					List.of(new Statement("Synthetic inference requiring review.", selected)),
					List.of(new Statement("Synthetic preparation exercise.", selected)),
					List.of("SIMULATED_EVIDENCE:" + document.assetId()), selected);
				output.addObject().put("type", "message").put("role", "assistant").put("status", "completed").putArray("content")
					.addObject().put("type", "output_text").put("text", json.writeValueAsString(
						new Decision(DecisionKind.REPORT, null, report, null, "Synthetic protocol report.")));
			}
			return OpenAiFixture.Reply.json(reply);
		});
	}
	private OpenAiSettings external() {
		var settings = (ObjectNode) json.valueToTree(openai);
		settings.put("mode", "EXTERNAL").put("endpoint", "https://api.openai.com/v1").put("api_key", "synthetic-offline-not-a-key")
			.put("external_calls_approved", true).put("approval_reference", "SYNTHETIC_OFFLINE_POLICY_TEST_NOT_EXECUTION_PERMISSION")
			.put("data_region", "SYNTHETIC_NO_REGION_GUARANTEE");
		return json.treeToValue(settings, OpenAiSettings.class);
	}
	private OpenAiSettings changedPrice() {
		var settings = (ObjectNode) json.valueToTree(openai);
		settings.put("price_label", "SYNTHETIC_SECOND_PRICE_POLICY");
		return json.treeToValue(settings, OpenAiSettings.class);
	}
	private ParsingService alternateParsing(OpenAiSettings settings) {
		return alternateParsing(settings, usage, jobMapper);
	}
	private ParsingService alternateParsing(OpenAiSettings settings, UsageBudgetService allowance, JobMapper clock) {
		return alternateParsing(settings, allowance, clock, dmx);
	}
	private ParsingService alternateParsing(OpenAiSettings settings, UsageBudgetService allowance, JobMapper clock, DmxApiSettings dmxSettings) {
		return new ParsingService(parsingMapper, assetMapper, assets, clock, jobs, usageMapper, allowance, idempotency,
			new ParsingSettings(true), providers, json, settings, dmxSettings, localAsr);
	}
	private AgentService alternateAgent(OpenAiSettings settings) {
		return alternateAgent(settings, usage, jobMapper);
	}
	private AgentService alternateAgent(OpenAiSettings settings, UsageBudgetService allowance, JobMapper clock) {
		return alternateAgent(settings, allowance, clock, dmx);
	}
	private AgentService alternateAgent(OpenAiSettings settings, UsageBudgetService allowance, JobMapper clock, DmxApiSettings dmxSettings) {
		return new AgentService(mapper, sources, clock, jobs, allowance, usageMapper, idempotency,
			new AgentSettings(true), json, events, settings, protocol, dmxSettings, dmxProtocol);
	}
	private void dmxReviewReplies(EvidenceModels.Document document) {
		var turn = new AtomicInteger();
		stub.respond(request -> {
			assertThat(request.path()).isEqualTo("/v1/chat/completions");
			var index = turn.getAndIncrement();
			var supplied = json.readTree(request.json().path("messages").get(1).path("content").asString());
			assertThat(supplied.path("completed_actions")).hasSize(index * 2);
			Decision decision;
			if (index < 4) {
				var name = switch (index) {
					case 0 -> "get_case_context"; case 1 -> "search_evidence"; case 2 -> "get_evidence_detail"; default -> "propose_slots";
				};
				var arguments = switch (index) {
					case 0 -> Map.of();
					case 1 -> Map.of("query", "synthetic", "per_source", 1);
					case 2 -> Map.of("evidence_id", document.items().getFirst().id(), "revision_id", document.revision().id());
					default -> Map.of("from", FROM, "to", TO, "duration_minutes", 30, "deadline", TO);
				};
				decision = new Decision(DecisionKind.TOOLS, List.of(new ToolRequest(name, json.valueToTree(arguments))),
					null, null, "Synthetic DMX read-only proposal.");
			} else {
				assertThat(index).isEqualTo(4);
				var citations = List.of(new Citation(document.items().getFirst().id(), document.revision().id()));
				var report = new Report(1, DmxApiSettings.REVIEW_VERSION, true,
					List.of(new Statement("Synthetic text observation, not an actual model assessment.", citations)),
					List.of(new Statement("Synthetic inference requiring review.", citations)),
					List.of(new Statement("Synthetic preparation exercise.", citations)),
					List.of("SIMULATED_EVIDENCE:" + document.assetId()), citations);
				decision = new Decision(DecisionKind.REPORT, null, report, null, "Synthetic DMX report.");
			}
			return OpenAiFixture.chat(json.writeValueAsString(decision), 0L);
		});
	}
	private <T> T transaction(java.util.function.Supplier<T> action) {
		var transaction = new TransactionTemplate(transactions);
		transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
		return transaction.execute(status -> action.get());
	}
	private Map<String, Long> counts() {
		var result = new LinkedHashMap<String, Long>();
		for (var table : List.of("material_parses", "agent_runs", "agent_inputs", "agent_executions", "agent_actions", "analysis_events",
			"processing_jobs", "job_input_snapshots", "outbox_events", "usage_reservations", "usage_budgets", "idempotency_records")) {
			result.put(table, count(table, alice.id));
		}
		return result;
	}
	private List<Map<String, Object>> budgetRows() {
		return db.queryForList("SELECT * FROM usage_budgets ORDER BY budget_key");
	}
	private <T> T decode(java.net.http.HttpResponse<byte[]> response, int expected, Class<T> type) {
		status(response, expected); return json.readValue(response.body(), type);
	}
	@Override void record(String name, Object value) throws Exception {
		var directory = Path.of(Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_EVIDENCE_DIR")));
		Files.writeString(directory.resolve(name + ".json"), json.writeValueAsString(Map.of(
			"source", Objects.requireNonNull(System.getenv("OFFERFLOW_AGENT_SOURCE")),
			"fixture", "Owned synthetic original bytes through protected HTTP, real MySQL/S3/media inspection, production handlers and local OpenAI protocol fixture; no external model or recognition-quality claim.",
			"endpoint", stub.endpoint(), "result", value)), StandardOpenOption.CREATE_NEW);
	}
}
