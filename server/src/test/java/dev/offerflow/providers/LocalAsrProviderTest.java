package dev.offerflow.providers;

import java.nio.file.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;
import dev.offerflow.assets.*;
import dev.offerflow.common.AppException;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.parsing.TranscriptAssembler;
import static dev.offerflow.providers.OpenAiFixture.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalAsrProviderTest {
	@TempDir Path directory;

	@Test void disabledOrUnsupportedPlatformsNeverProbeReadOriginalsOrFallback() {
		var originals = mock(OriginalInputs.class);
		var process = mock(LocalAsrProcess.class);
		var disabled = new LocalAsrProvider(new LocalAsrSettings(false, null, null), originals, JSON, process, true);
		assertThat(disabled.capability().unavailableReason()).isEqualTo("DISABLED");
		var unavailable = new LocalAsrProvider(new LocalAsrSettings(true, directory.resolve("absent"), "a".repeat(64)),
			originals, JSON, process, false);
		assertThat(unavailable.capability().unavailableReason()).isEqualTo("UNSUPPORTED_PLATFORM");
		assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> disabled.quote(media(LocalAsrFixture.wav())))
			.satisfies(failure -> assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.DISABLED));
		verifyNoInteractions(originals, process);
	}

	@Test void consentPinsTheExecutableAndCannotUpgradeAnOldOrProtocolPolicy() throws Exception {
		try (var fixture = new LocalAsrFixture(directory)) {
			var originals = mock(OriginalInputs.class);
			var nativeAsr = fixture.provider(originals, JSON);
			assertThat(nativeAsr.ready()).isTrue();
			var policy = nativeAsr.capability().policyId();
			assertThatCode(() -> nativeAsr.requireConsent(policy)).doesNotThrowAnyException();
			for (var stale : List.of("local-" + "0".repeat(40), "openai-" + "a".repeat(40))) {
				assertThatExceptionOfType(AppException.class).isThrownBy(() -> nativeAsr.requireConsent(stale))
					.satisfies(failure -> assertThat(failure.code()).isEqualTo("PROVIDER_POLICY_CHANGED"));
			}
			Files.writeString(fixture.settings.executable(), "changed reviewed binary");
			assertThat(nativeAsr.ready()).isFalse();
			assertThat(nativeAsr.capability().policyId()).isNull();
			assertThatExceptionOfType(AppException.class).isThrownBy(() -> nativeAsr.requireConsent(policy))
				.satisfies(failure -> assertThat(failure.code()).isEqualTo("LOCAL_ASR_DISABLED"));
			verifyNoInteractions(originals);
			assertThat(fixture.invocations()).isEmpty();
		}
	}

	@Test void sourceBoundNativeTextTimingAndUnknownWeightsAreKeptWithoutADemoOrCurrencyEstimate() throws Exception {
		try (var fixture = new LocalAsrFixture(directory)) {
			var source = source(fixture);
			var originals = mock(OriginalInputs.class);
			var input = original(source, originals);
			var nativeAsr = fixture.provider(originals, JSON);
			fixture.alter(value -> {
				var text = "native-boundary fixture ".repeat(9);
				((ObjectNode) value.path("segments").get(0)).put("text", text);
				value.put("transcript", text);
			});
			var result = nativeAsr.parse(source, new ProviderCall(() -> {}));
			var segments = TranscriptAssembler.localAudio(source.media(), result);
			assertThat(segments).singleElement().satisfies(segment -> {
				assertThat(segment.text()).isEqualTo("native-boundary fixture ".repeat(9));
				assertThat(segment.startMillis()).isZero(); assertThat(segment.endMillis()).isEqualTo(500);
			});
			assertThatExceptionOfType(dev.offerflow.parsing.ParsingFailure.class)
				.isThrownBy(() -> TranscriptAssembler.assemble(source.media(), result));
			assertThat(result.units()).isZero();
			assertThat(source.quote().simulated()).isFalse();
			assertThat(result.localRecognition().modelRevision()).isNull();
			assertThat(result.localRecognition().outputSha256()).isEqualTo(SyntheticAssets.sha256(fixture.lastOutput()));
			LocalAsrProvider.validateRecognition(result.localRecognition(), source.quote(), JSON);
			assertThat(fixture.invocations()).containsExactly(new LocalAsrFixture.Invocation(source.row().sourceSha256(), source.media().bytes()));
			verify(originals).open(eq(source.row().ownerId()), eq(source.row().assetId()), eq(4L), eq(source.media()), eq(LocalAsrSettings.MAX_BYTES), any());
			verify(input).close();
		}
	}

	@Test void unknownValuesWrongSourceAndNativeContractViolationsAreRejectedWithoutEchoingThePayload() throws Exception {
		List<Consumer<ObjectNode>> invalid = List.of(
			value -> value.put("cost", "SENSITIVE_REJECTED_CONTENT"),
			value -> value.put("input_sha256", "f".repeat(64)),
			value -> value.put("remote_provider_invoked", true),
			value -> value.put("model_revision_exposed", true),
			value -> value.put("sample_rate_hz", 8000),
			value -> value.put("input_frames", 16001),
			value -> value.put("analysis_elapsed_ms", "7"),
			value -> ((ObjectNode) value.path("segments").get(0)).put("duration_seconds", 2),
			value -> value.put("transcript", "SENSITIVE_REJECTED_CONTENT"),
			value -> value.remove("segments"));
		try (var fixture = new LocalAsrFixture(directory)) {
			var source = source(fixture);
			var originals = mock(OriginalInputs.class);
			original(source, originals);
			var nativeAsr = fixture.provider(originals, JSON);
			for (var mutation : invalid) {
				fixture.alter(mutation);
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> nativeAsr.parse(source, new ProviderCall(() -> {})))
					.satisfies(failure -> {
						assertThat(failure.problem()).isEqualTo(ProviderFailure.Problem.INVALID_RESPONSE);
						assertThat(failure.getMessage()).doesNotContain("SENSITIVE_REJECTED_CONTENT");
					});
			}
			assertThat(fixture.invocations()).hasSize(invalid.size());
		}
	}

	@Test void unsupportedOrOversizedInputsFailBeforeOpeningAnOriginalOrLaunchingRecognition() throws Exception {
		try (var fixture = new LocalAsrFixture(directory)) {
			var originals = mock(OriginalInputs.class);
			var nativeAsr = fixture.provider(originals, JSON);
			for (var media : List.of(
				new AssetModels.Media(AssetModels.Format.PNG, "a".repeat(64), 100, null, 2, 2, null),
				new AssetModels.Media(AssetModels.Format.WAV, "a".repeat(64), LocalAsrSettings.MAX_BYTES + 1, 1000L, null, null, null),
				new AssetModels.Media(AssetModels.Format.WAV, "a".repeat(64), 100, 60001L, null, null, null))) {
				assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> nativeAsr.quote(media));
			}
			verifyNoInteractions(originals);
			assertThat(fixture.invocations()).isEmpty();
		}
	}

	@Test void nativeProcessTimeoutOverflowAndRevokedFenceTerminateOnlyTheOwnedChild() throws Exception {
		for (var mode : List.of("timeout", "overflow", "fence")) {
			var pidFile = directory.resolve(mode + ".pid");
			var counter = new AtomicInteger();
			var call = new ProviderCall(mode.equals("timeout") ? 800 : 5000, () -> {
				if (mode.equals("fence") && counter.incrementAndGet() > 1) throw new ProviderFailure(ProviderFailure.Problem.SOURCE_UNAVAILABLE);
			});
			var script = "printf '%s' $$ > \"$1\"; "
				+ (mode.equals("overflow") ? "head -c 70000 /dev/zero; " : "") + "sleep 30";
			assertThatExceptionOfType(ProviderFailure.class).isThrownBy(() -> new LocalAsrProcess().invoke(Path.of("/bin/sh"),
				List.of("-c", script, "native-boundary-process-test", pidFile.toString()), call))
				.satisfies(failure -> assertThat(failure.problem()).isEqualTo(switch (mode) {
					case "timeout" -> ProviderFailure.Problem.TIMEOUT_UNKNOWN;
					case "overflow" -> ProviderFailure.Problem.INVALID_RESPONSE;
					default -> ProviderFailure.Problem.SOURCE_UNAVAILABLE;
				}));
			var pid = Long.parseLong(Files.readString(pidFile));
			assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
		}
	}

	private Source source(LocalAsrFixture fixture) throws Exception {
		var media = media(LocalAsrFixture.wav());
		var id = UUID.randomUUID();
		var quote = fixture.settings.quote(JSON);
		var row = new Row(id, UUID.randomUUID(), UUID.randomUUID(), id, null, UUID.randomUUID(), 4, media.sha256(),
			JSON.writeValueAsString(media), Scenario.SUCCESS, LocalAsrSettings.VERSION, JSON.writeValueAsString(quote), null, Instant.now());
		return new Source(row, media, quote);
	}
	private AssetSpool.File original(Source source, OriginalInputs originals) throws Exception {
		var path = directory.resolve("owned-input.wav");
		Files.write(path, LocalAsrFixture.wav());
		var input = mock(AssetSpool.File.class);
		when(input.path()).thenReturn(path);
		when(originals.open(eq(source.row().ownerId()), eq(source.row().assetId()), eq(4L), eq(source.media()),
			eq(LocalAsrSettings.MAX_BYTES), any())).thenReturn(input);
		return input;
	}
	private static AssetModels.Media media(byte[] bytes) throws Exception {
		return new AssetModels.Media(AssetModels.Format.WAV, SyntheticAssets.sha256(bytes), bytes.length, 500L, null, null, null);
	}
}
