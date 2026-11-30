package dev.offerflow.common;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import tools.jackson.databind.json.JsonMapper;

public final class RequestHash {
	private RequestHash() {}

	public static String of(JsonMapper json, Object input) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(input)));
		} catch (NoSuchAlgorithmException error) {
			throw new IllegalStateException("SHA-256 is required.", error);
		}
	}
}
