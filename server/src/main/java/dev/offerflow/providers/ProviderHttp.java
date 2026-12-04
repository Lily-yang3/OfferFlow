package dev.offerflow.providers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import java.util.function.Supplier;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.providers.ProviderFailure.Problem;

final class ProviderHttp implements AutoCloseable {
	private final URI endpoint;
	private final JsonMapper json;
	private final HttpClient http;

	ProviderHttp(URI endpoint, JsonMapper json) {
		this.endpoint = endpoint; this.json = json;
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
			.followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
			.proxy(new ProxySelector() {
				@Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
				@Override public void connectFailed(URI uri, SocketAddress address, IOException failure) {
					throw new IllegalStateException("Direct provider transport cannot use a proxy");
				}
			}).build();
	}

	JsonNode send(String path, HttpRequest.BodyPublisher body, String contentType, Supplier<String> authorization,
			ProviderCall call, boolean billable) {
		HttpRequest request;
		try {
			call.check();
			if (body.contentLength() < 0 || body.contentLength() > OpenAiSettings.MAX_REQUEST_BYTES) throw new ProviderFailure(Problem.INPUT_TOO_LARGE);
			var credential = authorization.get();
			call.check();
			request = HttpRequest.newBuilder(URI.create(endpoint + path))
				.timeout(Duration.ofMillis(call.remainingMillis())).header("Authorization", credential)
				.header("Content-Type", contentType).header("Accept", "application/json").POST(body).build();
		} catch (ProviderFailure notSent) { throw new ProviderFailure(notSent.problem(), 0L); }
		if (billable) call.beginBillableRequest();
		var future = http.sendAsync(request, info -> new LimitedBody());
		try {
			while (true) {
				call.check();
				HttpResponse<byte[]> response;
				try { response = future.get(Math.min(250, call.remainingMillis()), TimeUnit.MILLISECONDS); }
				catch (TimeoutException pending) { continue; }
				call.check();
				if (response.statusCode() == 429) throw new ProviderFailure(Problem.RATE_LIMITED);
				if (response.statusCode() >= 500) throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN);
				if (response.statusCode() != 200) throw new ProviderFailure(Problem.REJECTED);
				if (!response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT).startsWith("application/json")) {
					throw new ProviderFailure(Problem.INVALID_RESPONSE);
				}
				try {
					var result = json.readTree(response.body());
					if (result == null || !result.isObject()) throw new ProviderFailure(Problem.INVALID_RESPONSE);
					return result;
				} catch (JacksonException invalid) { throw new ProviderFailure(Problem.INVALID_RESPONSE); }
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN);
		} catch (ExecutionException failed) {
			if (failed.getCause() instanceof ProviderFailure provider) throw provider;
			throw new ProviderFailure(Problem.TIMEOUT_UNKNOWN);
		} finally {
			if (!future.isDone()) future.cancel(true);
		}
	}

	private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
		private final CompletableFuture<byte[]> result = new CompletableFuture<>();
		private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		private Flow.Subscription subscription;
		@Override public CompletionStage<byte[]> getBody() { return result; }
		@Override public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
		@Override public void onNext(List<ByteBuffer> buffers) {
			for (var buffer : buffers) {
				if (buffer.remaining() > OpenAiSettings.MAX_RESPONSE_BYTES - bytes.size()) {
					subscription.cancel(); result.completeExceptionally(new ProviderFailure(Problem.INVALID_RESPONSE)); return;
				}
				var value = new byte[buffer.remaining()];
				buffer.get(value); bytes.writeBytes(value);
			}
			subscription.request(1);
		}
		@Override public void onError(Throwable error) { result.completeExceptionally(error); }
		@Override public void onComplete() { result.complete(bytes.toByteArray()); }
	}
	@Override public void close() { http.close(); }
}
