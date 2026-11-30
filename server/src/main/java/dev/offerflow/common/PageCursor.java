package dev.offerflow.common;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.HttpStatus;

public record PageCursor(Instant createdAt, UUID id) {
	public String encode() {
		return Base64.getUrlEncoder().withoutPadding().encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
	}

	public static PageCursor decode(String value) {
		if (value == null) return null;
		try {
			if (value.length() > 200 || value.isBlank()) throw new IllegalArgumentException();
			var parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|", -1);
			if (parts.length != 2) throw new IllegalArgumentException();
			var time = Instant.parse(parts[0]);
			if (time.isBefore(Instant.parse("1000-01-01T00:00:00Z")) || time.isAfter(Instant.parse("9999-12-31T23:59:59.999999Z"))) {
				throw new IllegalArgumentException();
			}
			var id = UUID.fromString(parts[1]);
			if (!id.toString().equals(parts[1])) throw new IllegalArgumentException();
			return new PageCursor(time, id);
		} catch (IllegalArgumentException | DateTimeParseException error) {
			throw new AppException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "分页位置无效，请从第一页重新查询。");
		}
	}
}
