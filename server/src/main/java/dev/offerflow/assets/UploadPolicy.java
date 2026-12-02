package dev.offerflow.assets;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import dev.offerflow.common.AppException;
import dev.offerflow.assets.AssetModels.*;

public final class UploadPolicy {
	public static final Duration UPLOAD_WINDOW = Duration.ofHours(1);
	public static final String CLEANUP_STRATEGY = "conditional-create-permanent-empty-v1";
	private UploadPolicy() {}

	public static long byteLimit(Kind kind) {
		return switch (kind) { case AUDIO -> 200_000_000; case IMAGE -> 10_000_000; case PDF -> 20_000_000; };
	}

	public static void initialize(Initialize input) {
		if (input.fileName().isBlank() || input.fileName().length() > 200
				|| input.fileName().codePoints().anyMatch(c -> c < 32 || c == 127 || c == '/' || c == '\\')) {
			throw invalid("INVALID_FILE_NAME", "文件名不能包含路径或控制字符。");
		}
		var format = extension(input.fileName());
		if (format.kind() != input.kind()) throw invalid("FILE_TYPE_MISMATCH", "文件名与所选素材类型不一致。");
		if (input.bytes() <= 0 || input.bytes() > byteLimit(input.kind())) {
			throw new AppException(HttpStatus.CONTENT_TOO_LARGE, "FILE_SIZE_LIMIT", "文件为空或超过该类型的大小限制。");
		}
		var declared = input.declaredContentType();
		if (declared != null && !declared.isBlank()) {
			var contentType = declared.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
			var allowed = switch (format) {
				case MP3 -> Set.of("audio/mpeg", "audio/mp3");
				case M4A -> Set.of("audio/mp4", "audio/x-m4a");
				case WAV -> Set.of("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave");
				case PNG -> Set.of("image/png");
				case JPEG -> Set.of("image/jpeg");
				case PDF -> Set.of("application/pdf");
			};
			if (!contentType.equals("application/octet-stream") && !allowed.contains(contentType)) {
				throw invalid("FILE_TYPE_MISMATCH", "声明的文件类型与文件名不一致；实际内容仍需后台核验。");
			}
		}
	}

	public static Format extension(String name) {
		if (!name.contains(".")) throw invalid("UNSUPPORTED_FILE_TYPE", "文件名需包含受支持的扩展名。");
		return switch (name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
			case "mp3" -> Format.MP3; case "m4a" -> Format.M4A; case "wav" -> Format.WAV;
			case "png" -> Format.PNG; case "jpg", "jpeg" -> Format.JPEG; case "pdf" -> Format.PDF;
			default -> throw invalid("UNSUPPORTED_FILE_TYPE", "仅支持 MP3、M4A、WAV、PNG、JPEG 和 PDF。");
		};
	}

	// This validates a trusted inspector's findings, not browser-supplied metadata or file bytes.
	public static Problem media(Kind kind, String name, Digest expected, Media media) {
		if (media == null || media.format() == null) return Problem.CORRUPT_MEDIA;
		if (media.bytes() != expected.bytes() || !expected.sha256().equals(media.sha256())) return Problem.FILE_CHANGED;
		if (media.format().kind() != kind || media.format() != extension(name)) return Problem.TYPE_MISMATCH;
		if (media.bytes() <= 0 || media.bytes() > byteLimit(kind)) return Problem.LIMIT_EXCEEDED;
		return switch (kind) {
			case AUDIO -> {
				if (media.durationMillis() == null || media.durationMillis() <= 0
						|| media.width() != null || media.height() != null || media.pages() != null) yield Problem.CORRUPT_MEDIA;
				yield media.durationMillis() > 3_600_000 ? Problem.LIMIT_EXCEEDED : null;
			}
			case IMAGE -> {
				if (media.width() == null || media.height() == null || media.width() <= 0 || media.height() <= 0
						|| media.durationMillis() != null || media.pages() != null) yield Problem.CORRUPT_MEDIA;
				yield media.width() > 10_000 || media.height() > 10_000
					|| (long) media.width() * media.height() > 40_000_000 ? Problem.LIMIT_EXCEEDED : null;
			}
			case PDF -> {
				if (media.pages() == null || media.pages() <= 0 || media.durationMillis() != null
						|| media.width() != null || media.height() != null) yield Problem.CORRUPT_MEDIA;
				yield media.pages() > 100 ? Problem.LIMIT_EXCEEDED : null;
			}
		};
	}

	private static AppException invalid(String code, String message) {
		return new AppException(HttpStatus.BAD_REQUEST, code, message);
	}
}
