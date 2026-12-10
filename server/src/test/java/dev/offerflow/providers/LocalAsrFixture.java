package dev.offerflow.providers;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.sound.sampled.AudioSystem;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.assets.SyntheticAssets;
import static org.mockito.Mockito.*;

/** Controlled native-boundary output only. This fixture never invokes SpeechTranscriber. */
public final class LocalAsrFixture implements AutoCloseable {
	public record Invocation(String sourceSha256, long bytes) {}
	public final LocalAsrSettings settings;
	final LocalAsrProcess process = mock(LocalAsrProcess.class);
	private final List<Invocation> invocations = new ArrayList<>();
	private Consumer<ObjectNode> alter = ignored -> {};
	private ProviderFailure failure;
	private byte[] lastOutput;

	public LocalAsrFixture(Path directory) throws Exception {
		Files.createDirectories(directory);
		var executable = Files.createTempFile(directory, "native-boundary-fixture-", ".bin");
		var bytes = "SYNTHETIC_BOUNDARY_ONLY_NOT_AN_ASR_EXECUTABLE".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		Files.write(executable, bytes);
		Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
		settings = new LocalAsrSettings(true, executable.toAbsolutePath(), SyntheticAssets.sha256(bytes));
		when(process.invoke(eq(settings.executable()), anyList(), any())).thenAnswer(call -> {
			List<String> args = call.getArgument(1);
			ProviderCall fence = call.getArgument(2);
			fence.check();
			if (args.equals(List.of("probe"))) return OpenAiFixture.JSON.writeValueAsBytes(java.util.Map.of(
				"schema_version", LocalAsrSettings.CONTRACT, "operation", "probe", "locale", "zh_CN", "installed", true));
			if (args.size() != 3 || !args.getFirst().equals("transcribe")) throw new AssertionError("Unexpected native fixture arguments");
			var path = Path.of(args.get(1));
			invocations.add(new Invocation(args.get(2), Files.size(path)));
			if (failure != null) throw failure;
			try (var audio = AudioSystem.getAudioInputStream(path.toFile())) {
				double duration = audio.getFrameLength() / (double) audio.getFormat().getFrameRate();
				var value = OpenAiFixture.JSON.createObjectNode()
					.put("schema_version", LocalAsrSettings.CONTRACT).put("operation", "transcribe")
					.put("provider", "apple-speech-transcriber-on-device").put("locale", "zh_CN")
					.put("model_revision_exposed", false).put("remote_provider_invoked", false)
					.put("asset_installation_requested", false).put("microphone_used", false)
					.put("os_version", "SYNTHETIC_BOUNDARY_FIXTURE_NOT_AN_ASR_OBSERVATION")
					.put("input_sha256", args.get(2)).put("input_bytes", Files.size(path)).put("input_frames", audio.getFrameLength())
					.put("sample_rate_hz", audio.getFormat().getSampleRate()).put("input_duration_seconds", duration)
					.put("analysis_elapsed_ms", 7).put("transcript", "synthetic native-boundary text; not recognized audio");
				value.putArray("segments").addObject().put("text", value.path("transcript").asString())
					.put("start_seconds", 0).put("duration_seconds", duration);
				alter.accept(value);
				lastOutput = OpenAiFixture.JSON.writeValueAsBytes(value);
				return lastOutput.clone();
			}
		});
	}
	public LocalAsrProvider provider(OriginalInputs originals, JsonMapper json) {
		return new LocalAsrProvider(settings, originals, json, process, true);
	}
	public List<Invocation> invocations() { return List.copyOf(invocations); }
	public byte[] lastOutput() { return lastOutput.clone(); }
	public void alter(Consumer<ObjectNode> change) { alter = change; }
	public void fail(ProviderFailure problem) { failure = problem; }
	public void reset() { invocations.clear(); alter = ignored -> {}; failure = null; lastOutput = null; }
	public static byte[] wav() {
		var bytes = SyntheticAssets.wav();
		// A shorter 16 kHz tone fixture, not speech and not an ASR quality sample.
		ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 16000).putInt(28, 32000);
		return bytes;
	}
	@Override public void close() throws Exception { Files.delete(settings.executable()); }
}
