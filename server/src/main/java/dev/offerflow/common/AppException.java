package dev.offerflow.common;

import java.util.Map;
import org.springframework.http.HttpStatus;

public final class AppException extends RuntimeException {
	private static final long serialVersionUID = 1L;
	private final HttpStatus status;
	private final String code;
	private final Map<String, String> details;

	public AppException(HttpStatus status, String code, String message) {
		this(status, code, message, Map.of());
	}

	public AppException(HttpStatus status, String code, String message, Map<String, String> details) {
		super(message);
		this.status = status;
		this.code = code;
		this.details = Map.copyOf(details);
	}

	public HttpStatus status() { return status; }
	public String code() { return code; }
	public Map<String, String> details() { return details; }

	public static AppException notFound() {
		return new AppException(HttpStatus.NOT_FOUND, "NOT_FOUND", "记录不存在或不属于当前账号。");
	}

	public static AppException conflict() {
		return new AppException(HttpStatus.CONFLICT, "VERSION_CONFLICT", "记录已被修改，请刷新后再操作。");
	}
}
