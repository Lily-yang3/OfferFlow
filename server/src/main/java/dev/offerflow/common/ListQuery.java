package dev.offerflow.common;

import java.util.List;
import java.util.function.Function;

public final class ListQuery {
	private ListQuery() {}

	public record Page<T>(List<T> items, String nextCursor) {}

	public static String search(String query) {
		return query == null || query.isBlank() ? null : "%" + query.strip()
			.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
	}

	public static <T> Page<T> page(List<T> rows, int limit, Function<T, PageCursor> cursor) {
		var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
		return new Page<>(items, rows.size() > limit ? cursor.apply(items.getLast()).encode() : null);
	}
}
