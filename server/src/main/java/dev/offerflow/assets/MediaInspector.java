package dev.offerflow.assets;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.JobModels.Failure;
import dev.offerflow.jobs.JobWorker;
import dev.offerflow.assets.AssetModels.*;

public final class MediaInspector {
	private static final Logger log = LoggerFactory.getLogger(MediaInspector.class);
	private final AssetSettings settings;
	private final JsonMapper json;
	public MediaInspector(AssetSettings settings, JsonMapper json) { this.settings = settings; this.json = json; }

	public Verification inspect(Row row, AssetSpool.File file) throws IOException {
		var actual = magic(file.path());
		if (actual == null || actual != UploadPolicy.extension(row.fileName()) || actual.kind() != row.kind()) {
			return rejected(row, Problem.TYPE_MISMATCH);
		}
		try {
			return actual == Format.PDF ? pdf(row, file) : audiovisual(row, file, actual);
		} catch (Rejected failure) { return rejected(row, failure.problem); }
		catch (JacksonException | ArithmeticException | NumberFormatException invalid) { return rejected(row, Problem.CORRUPT_MEDIA); }
	}

	static Format magic(Path path) throws IOException {
		byte[] b;
		try (var input = Files.newInputStream(path)) { b = input.readNBytes(16); }
		if (b.length < 8) return null;
		if (java.util.Arrays.equals(java.util.Arrays.copyOf(b, 8), new byte[]{(byte)137,80,78,71,13,10,26,10})) return Format.PNG;
		if ((b[0] & 255) == 255 && (b[1] & 255) == 216 && (b[2] & 255) == 255) return Format.JPEG;
		var text = new String(b, StandardCharsets.ISO_8859_1);
		if (text.startsWith("%PDF-")) return Format.PDF;
		if (text.startsWith("RIFF") && text.length() >= 12 && text.substring(8, 12).equals("WAVE")) return Format.WAV;
		if (text.startsWith("ID3") || ((b[0] & 255) == 255 && (b[1] & 224) == 224)) return Format.MP3;
		if (text.length() >= 12 && text.substring(4, 8).equals("ftyp")) return Format.M4A;
		return null;
	}

	private Verification pdf(Row row, AssetSpool.File file) {
		var info = run(file.path(), 15, List.of("pdfinfo", "/input/source"));
		if (info.output().contains("Incorrect password") || line(info.output(), "Encrypted:").startsWith("yes")) {
			throw new Rejected(Problem.ENCRYPTED_PDF);
		}
		success(info);
		var pages = integer(line(info.output(), "Pages:"));
		var media = new Media(Format.PDF, file.digest().sha256(), file.digest().bytes(), null, null, null, pages);
		check(row, file, media);
		var rendered = run(file.path(), 65, List.of("pdftoppm", "-r", "18", "-scale-to", "512", "-png", "/input/source", "/work/page"));
		success(rendered);
		if (!rendered.output().isBlank()) throw new Rejected(Problem.CORRUPT_MEDIA);
		return accepted(row, media);
	}

	private Verification audiovisual(Row row, AssetSpool.File file, Format format) {
		var probe = run(file.path(), 15, List.of("ffprobe", "-v", "error", "-max_alloc", "67108864",
			"-protocol_whitelist", "file,pipe", "-show_streams", "-show_format", "-of", "json", "/input/source"));
		success(probe);
		var data = json.readTree(probe.output());
		var streams = data.path("streams");
		var container = data.path("format").path("format_name").asString("");
		if (!streams.isArray() || streams.isEmpty()) throw new Rejected(Problem.CORRUPT_MEDIA);
		var audio = new ArrayList<JsonNode>();
		var video = new ArrayList<JsonNode>();
		for (var stream : streams) {
			switch (stream.path("codec_type").asString("")) {
				case "audio" -> audio.add(stream);
				case "video" -> video.add(stream);
				default -> throw new Rejected(Problem.TYPE_MISMATCH);
			}
		}
		Media media;
		if (format.kind() == Kind.AUDIO) {
			if (audio.size() != 1 || !video.isEmpty()
					|| !(switch (format) { case MP3 -> container.equals("mp3"); case WAV -> container.equals("wav");
						case M4A -> List.of(container.split(",")).contains("mp4"); default -> false; })) {
				throw new Rejected(Problem.TYPE_MISMATCH);
			}
			var duration = millis(data.path("format").path("duration").asString(""));
			media = new Media(format, file.digest().sha256(), file.digest().bytes(), duration, null, null, null);
		} else {
			if (video.size() != 1 || !audio.isEmpty() || !video.getFirst().path("codec_name").asString("")
					.equals(format == Format.PNG ? "png" : "mjpeg")) throw new Rejected(Problem.TYPE_MISMATCH);
			var stream = video.getFirst();
			media = new Media(format, file.digest().sha256(), file.digest().bytes(), null,
				stream.path("width").asInt(0), stream.path("height").asInt(0), null);
		}
		check(row, file, media);
		var decode = new ArrayList<>(List.of("ffmpeg", "-v", "error", "-xerror", "-nostdin", "-nostats",
			"-max_alloc", "67108864", "-protocol_whitelist", "file,pipe", "-i", "/input/source", "-map",
			format.kind() == Kind.AUDIO ? "0:a:0" : "0:v:0"));
		if (format.kind() == Kind.IMAGE) decode.addAll(List.of("-frames:v", "2"));
		decode.addAll(List.of("-progress", "pipe:1", "-f", "null", "-"));
		var decoded = run(file.path(), 65, decode);
		success(decoded);
		if (format.kind() == Kind.IMAGE) {
			if (integer(lastProgress(decoded.output(), "frame")) != 1) throw new Rejected(Problem.TYPE_MISMATCH);
		} else {
			var decodedMillis = new BigDecimal(lastProgress(decoded.output(), "out_time_us"))
				.divide(BigDecimal.valueOf(1000), 0, RoundingMode.CEILING).longValueExact();
			if (decodedMillis <= 0) throw new Rejected(Problem.CORRUPT_MEDIA);
			media = new Media(format, media.sha256(), media.bytes(), Math.max(media.durationMillis(), decodedMillis), null, null, null);
			check(row, file, media);
		}
		return accepted(row, media);
	}

	private static void check(Row row, AssetSpool.File file, Media media) {
		var failure = UploadPolicy.media(row.kind(), row.fileName(), file.digest(), media);
		if (failure != null) throw new Rejected(failure);
	}
	private static Verification accepted(Row row, Media media) { return new Verification(row.id(), row.sha256(), true, null, media); }
	private static Verification rejected(Row row, Problem problem) { return new Verification(row.id(), row.sha256(), false, problem, null); }
	private static String line(String output, String name) {
		return output.lines().filter(line -> line.startsWith(name)).map(line -> line.substring(name.length()).strip()).findFirst().orElse("");
	}
	private static String lastProgress(String output, String key) {
		return output.lines().filter(line -> line.startsWith(key + "=")).map(line -> line.substring(key.length() + 1).strip())
			.reduce((first, last) -> last).orElse("");
	}
	private static int integer(String value) { return Integer.parseInt(value); }
	private static long millis(String value) {
		return new BigDecimal(value).multiply(BigDecimal.valueOf(1000)).setScale(0, RoundingMode.CEILING).longValueExact();
	}
	private static final class Rejected extends RuntimeException {
		private static final long serialVersionUID = 1L;
		final Problem problem;
		Rejected(Problem problem) { super(problem.name()); this.problem = problem; }
	}
	private record Result(int status, String output, boolean overflow) {}
	private static void success(Result result) {
		if (result.overflow() || result.status() == 124 || result.status() == 137) throw new Rejected(Problem.LIMIT_EXCEEDED);
		if (result.status() != 0) throw new Rejected(Problem.CORRUPT_MEDIA);
	}

	private Result run(Path file, int seconds, List<String> command) {
		var name = "offerflow-inspector-" + UUID.randomUUID();
		Process process = null;
		try {
			var uid = Files.getAttribute(file, "unix:uid");
			var gid = Files.getAttribute(file, "unix:gid");
			if (uid.equals(0) || file.toString().contains(",")) throw new IOException("Inspector requires a non-root spool owner and a mount-safe path");
			var args = new ArrayList<>(List.of("docker", "--context", settings.dockerContext(), "run", "--rm", "--pull=never",
				"--name", name, "--label", "dev.offerflow.inspector=" + name,
				"--label", "dev.offerflow.workspace=" + settings.workspaceId(), "--network", "none", "--read-only",
				"--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--user", uid + ":" + gid,
				"--cpus", "1", "--memory", "512m", "--memory-swap", "512m", "--pids-limit", "64",
				"--tmpfs", "/work:rw,noexec,nosuid,size=67108864,mode=1777",
				"--tmpfs", "/tmp:rw,noexec,nosuid,size=16777216,mode=1777",
				"--mount", "type=bind,source=" + file + ",target=/input/source,readonly",
				settings.inspectorImage(), "timeout", "--signal=KILL", String.valueOf(seconds)));
			args.addAll(command);
			process = new ProcessBuilder(args).redirectErrorStream(true).start();
			var running = process;
			try (var reader = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory())) {
				var output = reader.submit(() -> bounded(running));
				if (!process.waitFor(seconds + 15L, TimeUnit.SECONDS)) {
					process.destroyForcibly();
					throw new JobWorker.WorkFailure(Failure.TRANSIENT_FAILURE);
				}
				var result = output.get(5, TimeUnit.SECONDS);
				if (process.exitValue() >= 125 && process.exitValue() <= 127) throw new JobWorker.WorkFailure(Failure.TRANSIENT_FAILURE);
				return new Result(process.exitValue(), result.output(), result.overflow());
			}
		} catch (IOException | ExecutionException | TimeoutException failure) {
			log.atWarn().addKeyValue("event", "asset_inspector_unavailable")
				.addKeyValue("error_type", failure.getClass().getSimpleName()).log("Constrained inspector could not complete");
			throw new JobWorker.WorkFailure(Failure.TRANSIENT_FAILURE);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new JobWorker.WorkFailure(Failure.TRANSIENT_FAILURE);
		} finally {
			if (process != null && process.isAlive()) process.destroyForcibly();
			remove(name);
		}
	}

	private static Result bounded(Process process) throws IOException {
		try (var input = process.getInputStream(); var output = new ByteArrayOutputStream()) {
			var buffer = new byte[8192];
			boolean overflow = false;
			int size;
			while ((size = input.read(buffer)) != -1) {
				if (output.size() + size <= 65_536) output.write(buffer, 0, size);
				else overflow = true;
			}
			return new Result(0, output.toString(StandardCharsets.UTF_8), overflow);
		}
	}

	private void remove(String name) {
		try {
			var command = new ProcessBuilder("docker", "--context", settings.dockerContext(), "rm", "-f", name)
				.redirectErrorStream(true).start();
			if (!command.waitFor(Duration.ofSeconds(10))) {
				command.destroyForcibly();
				log.atError().addKeyValue("event", "asset_inspector_cleanup_timeout")
					.addKeyValue("container", name).log("Check this exact owned inspector container");
			} else if (command.exitValue() != 0) {
				var output = new String(command.getInputStream().readNBytes(8192), StandardCharsets.UTF_8);
				if (!output.contains("No such container")) {
					log.atError().addKeyValue("event", "asset_inspector_cleanup_failed").addKeyValue("container", name)
						.log("Docker rejected cleanup of this exact owned inspector container");
				}
			}
		} catch (IOException failure) {
			log.atError().addKeyValue("event", "asset_inspector_cleanup_failed").addKeyValue("container", name)
				.log("Docker unavailable while removing this exact owned inspector container");
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			log.atWarn().addKeyValue("event", "asset_inspector_cleanup_interrupted").addKeyValue("container", name)
				.log("The inspector also has its own bounded timeout; check this exact container");
		}
	}
}
