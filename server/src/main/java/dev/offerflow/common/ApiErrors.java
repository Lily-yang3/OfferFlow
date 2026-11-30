package dev.offerflow.common;

import java.io.IOException;
import java.beans.PropertyEditorSupport;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.databind.json.JsonMapper;

@RestControllerAdvice
public class ApiErrors {
	private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

	@InitBinder
	void canonicalIdentifiers(WebDataBinder binder) {
		// A converter alone can fall back to Spring's lenient UUID property editor.
		binder.registerCustomEditor(UUID.class, new PropertyEditorSupport() {
			@Override
			public void setAsText(String value) {
				var id = UUID.fromString(value);
				if (!id.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException("Expected a canonical UUID.");
				setValue(id);
			}
		});
	}

	public record ErrorBody(String code, String message, String requestId, boolean retryable, Map<String, String> details) {}

	public static ErrorBody body(String code, String message, HttpServletRequest request) {
		return new ErrorBody(code, message, RequestIds.get(request), false, Map.of());
	}

	@ExceptionHandler(AppException.class)
	ResponseEntity<ErrorBody> application(AppException error, HttpServletRequest request) {
		return ResponseEntity.status(error.status()).body(new ErrorBody(
			error.code(), error.getMessage(), RequestIds.get(request), false, error.details()));
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ResponseEntity<ErrorBody> validation(MethodArgumentNotValidException error, HttpServletRequest request) {
		var fields = error.getBindingResult().getFieldErrors().stream().collect(Collectors.toMap(
			field -> field.getField(), field -> "字段内容不符合要求。", (first, next) -> first));
		return ResponseEntity.badRequest().body(new ErrorBody("VALIDATION_FAILED", "请检查填写内容。", RequestIds.get(request), false, fields));
	}

	@ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
		ConstraintViolationException.class, ServletRequestBindingException.class})
	ResponseEntity<ErrorBody> invalidRequest(Exception error, HttpServletRequest request) {
		return ResponseEntity.badRequest().body(body("INVALID_REQUEST", "请求格式或参数不正确。", request));
	}

	@ExceptionHandler(NoResourceFoundException.class)
	ResponseEntity<ErrorBody> missing(NoResourceFoundException error, HttpServletRequest request) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body("NOT_FOUND", "接口不存在。", request));
	}

	@ExceptionHandler(HttpRequestMethodNotSupportedException.class)
	ResponseEntity<ErrorBody> method(HttpRequestMethodNotSupportedException error, HttpServletRequest request) {
		return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).headers(error.getHeaders())
			.body(body("METHOD_NOT_ALLOWED", "此接口不支持该请求方法。", request));
	}

	@ExceptionHandler(HttpMediaTypeNotSupportedException.class)
	ResponseEntity<ErrorBody> contentType(HttpMediaTypeNotSupportedException error, HttpServletRequest request) {
		return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).headers(error.getHeaders())
			.body(body("UNSUPPORTED_MEDIA_TYPE", "请求内容类型不正确。", request));
	}

	@ExceptionHandler({TransientDataAccessException.class, CannotGetJdbcConnectionException.class})
	ResponseEntity<ErrorBody> unavailable(Exception error, HttpServletRequest request) {
		log.error("Data access unavailable: request_id={}, type={}", RequestIds.get(request), error.getClass().getName());
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
			.body(new ErrorBody("DEPENDENCY_UNAVAILABLE", "服务暂时不可用，请稍后重试。", RequestIds.get(request), true, Map.of()));
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<ErrorBody> unexpected(Exception error, HttpServletRequest request) {
		log.error("Request failed: request_id={}, type={}", RequestIds.get(request), error.getClass().getName());
		return ResponseEntity.internalServerError().body(body("INTERNAL_ERROR", "请求未能完成，请保留请求编号以便排查。", request));
	}

	@Component
	public static class Writer {
		private final JsonMapper json;
		public Writer(JsonMapper json) { this.json = json; }

		public void error(HttpServletRequest request, HttpServletResponse response, int status, String code, String message) throws IOException {
			error(request, response, status, code, message, false);
		}

		public void error(HttpServletRequest request, HttpServletResponse response, int status, String code, String message, boolean retryable) throws IOException {
			response.setStatus(status);
			response.setContentType("application/json;charset=UTF-8");
			json.writeValue(response.getOutputStream(), new ErrorBody(code, message, RequestIds.get(request), retryable, Map.of()));
		}
	}
}
