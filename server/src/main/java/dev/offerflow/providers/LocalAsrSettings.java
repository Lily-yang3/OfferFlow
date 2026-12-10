package dev.offerflow.providers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.boot.context.properties.ConfigurationProperties;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.RequestHash;
import dev.offerflow.parsing.UsageModels;

@ConfigurationProperties("offerflow.local-asr")
public record LocalAsrSettings(boolean enabled, Path executable, String executableSha256) {
	public static final String VERSION = "apple-speech-v1";
	public static final String CURRENCY = "LOCAL_NO_FEE";
	public static final String SCOPE = "apple-local-asr";
	public static final String LOCALE = "zh_CN";
	public static final long MAX_BYTES = 2 * 1024 * 1024;
	public static final long MAX_DURATION_MILLIS = 60_000;
	public static final int MAX_TEXT = 8000;
	public static final int MAX_SEGMENTS = 32;
	public static final String CONTRACT = "offerflow-native-asr/1";

	public record Policy(String contract, String engine, String executableSha256, String locale,
		String inputEncoding, long maxBytes, long maxDurationMillis, long deadlineMillis, int maxOutputBytes,
		int maxTextCharacters, int maxSegments, String supplierAccounting, String modelRevision) {}
	public record Capability(boolean configured, boolean enabled, String processorVersion, String engine,
		String locale, String currency, String policyId, String unavailableReason) {}

	public boolean executableBound() {
		if (!enabled || executable == null || !executable.isAbsolute() || executableSha256 == null
				|| !executableSha256.matches("[a-f0-9]{64}")) return false;
		try {
			if (!Files.isRegularFile(executable, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(executable)
					|| Files.size(executable) < 1 || Files.size(executable) > 16 * 1024 * 1024) return false;
			var permissions = Files.getPosixFilePermissions(executable, LinkOption.NOFOLLOW_LINKS);
			if (permissions.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)
					|| permissions.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)) return false;
			try (var input = Files.newInputStream(executable)) {
				var bytes = input.readNBytes(16 * 1024 * 1024 + 1);
				return bytes.length <= 16 * 1024 * 1024
					&& executableSha256.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
			}
		} catch (IOException unavailable) { return false; }
		catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
	}

	public Policy policy() {
		return new Policy(CONTRACT, "apple-speech-transcriber-on-device", executableSha256, LOCALE,
			"PCM_16_MONO_16000_WAV", MAX_BYTES, MAX_DURATION_MILLIS, OpenAiSettings.CALL_MILLIS,
			LocalAsrProcess.MAX_OUTPUT, MAX_TEXT, MAX_SEGMENTS, "NO_PROVIDER_CHARGE", null);
	}
	public String policyId(JsonMapper json) { return "local-" + RequestHash.of(json, policy()).substring(0, 40); }
	public UsageModels.Quote quote(JsonMapper json) {
		// This is an invocation receipt with no supplier charge, not a CNY estimate or a demo tariff.
		return new UsageModels.Quote(CURRENCY, policyId(json), 0L, 1,
			new UsageModels.Limits(0, 0, 0), json.writeValueAsString(policy()), SCOPE);
	}
}
