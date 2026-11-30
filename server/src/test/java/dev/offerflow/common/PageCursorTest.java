package dev.offerflow.common;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import static org.assertj.core.api.Assertions.*;

class PageCursorTest {
	@Test
	void retainsMicrosecondsAndTheTieBreakingId() {
		var cursor = new PageCursor(Instant.parse("2026-01-01T12:34:56.123456Z"), UUID.randomUUID());
		assertThat(PageCursor.decode(cursor.encode())).isEqualTo(cursor);
		assertThat(PageCursor.decode(null)).isNull();
	}

	@Test
	void acceptsBothMysqlDatetimeBoundaries() {
		for (var value : new String[] {"1000-01-01T00:00:00Z", "9999-12-31T23:59:59.999999Z"}) {
			var cursor = new PageCursor(Instant.parse(value), UUID.randomUUID());
			assertThat(PageCursor.decode(cursor.encode())).isEqualTo(cursor);
		}
	}

	@ParameterizedTest
	@MethodSource("invalidCursors")
	void rejectsMalformedOrOutOfRangeCursors(String value) {
		assertThatThrownBy(() -> PageCursor.decode(value)).isInstanceOfSatisfying(AppException.class, error -> {
			assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST);
			assertThat(error.code()).isEqualTo("INVALID_CURSOR");
		});
	}

	static Stream<String> invalidCursors() {
		var id = UUID.randomUUID();
		return Stream.of("", "!not-base64", "a".repeat(201),
			encode("2026-01-01T00:00:00Z|1-1-1-1-1"),
			encode("0999-12-31T23:59:59Z|" + id),
			encode("+10000-01-01T00:00:00Z|" + id),
			encode("not-a-date|" + id), encode("2026-01-01T00:00:00Z|" + id + "|extra"));
	}

	private static String encode(String text) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}
}
