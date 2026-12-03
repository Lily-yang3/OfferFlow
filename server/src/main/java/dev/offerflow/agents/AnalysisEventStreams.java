package dev.offerflow.agents;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.common.RequestIds;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class AnalysisEventStreams {
	static final int MAX_CONNECTIONS = 24, PER_OWNER = 4, MAX_BYTES = 16_384;
	static final long LIFETIME_MS = 60_000, HEARTBEAT_MS = 10_000, SLOW_CLIENT_MS = 5_000;
	private static final Logger log = LoggerFactory.getLogger(AnalysisEventStreams.class);
	private final ConcurrentMap<UUID, Stream> connections = new ConcurrentHashMap<>();
	private final ThreadPoolExecutor readers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
		new ArrayBlockingQueue<>(MAX_CONNECTIONS), Thread.ofPlatform().daemon().name("analysis-event-read-", 0).factory());
	private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(
		Thread.ofPlatform().daemon().name("analysis-event-tick").factory());
	private final AnalysisEvents events;
	private final JsonMapper json;
	private final MeterRegistry metrics;
	private final Clock clock;
	private volatile boolean stopped;

	public AnalysisEventStreams(AnalysisEvents events, JsonMapper json, MeterRegistry metrics, Clock clock) {
		this.events = events; this.json = json; this.metrics = metrics; this.clock = clock;
		metrics.gauge("offerflow.analysis.stream.active", connections, Map::size);
		metrics.gauge("offerflow.analysis.stream.pending", readers, executor -> executor.getQueue().size());
		ticker.scheduleWithFixedDelay(() -> connections.values().forEach(this::submit), 1, 1, TimeUnit.SECONDS);
	}

	public void open(UUID owner, UUID run, String after, HttpServletRequest request, HttpServletResponse response) throws IOException {
		var session = request.getSession(false);
		var access = new AnalysisSession(session, session == null ? "" : session.getId(), owner);
		var rejected = access.rejection(clock.millis());
		if (rejected != null) throw new AppException(HttpStatus.UNAUTHORIZED, rejected, "登录已失效或账号已变化，请重新登录。");
		synchronized (connections) {
			if (stopped || connections.size() >= MAX_CONNECTIONS
					|| connections.values().stream().filter(stream -> stream.owner.equals(owner)).count() >= PER_OWNER) {
				metrics.counter("offerflow.analysis.stream.refused").increment();
				throw new AppException(HttpStatus.TOO_MANY_REQUESTS, "ANALYSIS_STREAM_LIMIT", "实时连接已达上限；请关闭其他复盘页后重连。");
			}
			response.setStatus(200);
			response.setContentType("text/event-stream;charset=UTF-8");
			response.setHeader("Cache-Control", "no-store");
			response.setHeader("X-Accel-Buffering", "no");
			response.setBufferSize(MAX_BYTES);
			var async = request.startAsync();
			async.setTimeout(LIFETIME_MS + SLOW_CLIENT_MS);
			var stream = new Stream(owner, run, after, access, RequestIds.get(request), async, response.getOutputStream());
			connections.put(stream.id, stream);
			async.addListener(stream);
			try {
				stream.output.setWriteListener(stream);
				submit(stream);
			} catch (RuntimeException failure) {
				stream.close("error");
				throw failure;
			}
		}
	}

	private void submit(Stream stream) {
		if (stream.closed || !stream.reading.compareAndSet(false, true)) return;
		try {
			readers.execute(() -> {
				try { stream.poll(); }
				catch (AppException rejected) {
					var reset = rejected.status() == HttpStatus.CONFLICT;
					stream.signal(reset ? "reset" : "revoked", rejected.code(), reset ? "reset" : "revoked");
				} catch (RuntimeException failure) {
					log.atWarn().addKeyValue("event", "analysis_stream_error").addKeyValue("request_id", stream.requestId)
						.addKeyValue("error_code", "STREAM_UNAVAILABLE").log("Analysis stream stopped; refresh its snapshot before reconnecting");
					stream.signal("error", "STREAM_UNAVAILABLE", "error");
				} finally { stream.reading.set(false); }
			});
		} catch (RejectedExecutionException full) {
			stream.reading.set(false);
			stream.signal("error", "STREAM_UNAVAILABLE", "error");
		}
	}

	@PreDestroy
	@EventListener(ContextClosedEvent.class)
	public void shutdown() {
		synchronized (connections) { stopped = true; }
		ticker.shutdownNow();
		connections.values().forEach(stream -> stream.close("shutdown"));
		readers.shutdownNow();
	}

	private String frame(String type, String id, Object value) {
		return (id == null ? "" : "id: " + id + "\n") + "event: " + type + "\ndata: " + json.writeValueAsString(value) + "\n\n";
	}

	private final class Stream implements WriteListener, AsyncListener {
		final UUID id = UUID.randomUUID(), owner, run;
		final AnalysisSession access;
		final String requestId;
		final AsyncContext async;
		final ServletOutputStream output;
		final AtomicBoolean reading = new AtomicBoolean();
		final long opened = clock.millis();
		volatile boolean closed;
		String cursor;
		boolean started;
		long lastSent = opened, blockedSince;
		Stream(UUID owner, UUID run, String cursor, AnalysisSession access, String requestId, AsyncContext async, ServletOutputStream output) {
			this.owner = owner; this.run = run; this.cursor = cursor; this.access = access;
			this.requestId = requestId; this.async = async; this.output = output;
		}

		void poll() {
			synchronized (this) {
				if (closed) return;
				var rejected = access.rejection(clock.millis());
				if (rejected != null) { signal("revoked", rejected, "revoked"); return; }
				if (!ready()) return;
			}
			// A short consistent read finishes before any network write. Nothing private is queued for a stalled socket.
			var batch = events.read(owner, run, cursor);
			events.confirmAccess(owner, run);
			synchronized (this) {
				if (closed) return;
				var now = clock.millis();
				var rejected = access.rejection(now);
				if (rejected != null) { signal("revoked", rejected, "revoked"); return; }
				if (!ready()) return;
				var payload = new StringBuilder();
				if (!started) payload.append(frame("ready", null, Map.of("cursor", cursor)));
				var next = cursor;
				for (var event : batch.events()) {
					payload.append(frame("phase", event.sequence(), event));
					next = event.sequence();
				}
				var terminal = batch.terminal() && !batch.more();
				var renew = now - opened >= LIFETIME_MS;
				if (terminal || renew) payload.append(frame("end", null, Map.of("cursor", next, "reason", terminal ? "TERMINAL" : "RENEW")));
				else if (started && batch.events().isEmpty() && now - lastSent >= HEARTBEAT_MS) {
					payload.append(frame("heartbeat", null, Map.of("cursor", next)));
				}
				if (!payload.isEmpty() && send(payload.toString())) {
					cursor = next;
					started = true;
					lastSent = now;
					if (terminal || renew) close(terminal ? "terminal" : "renew");
				}
			}
		}

		private boolean ready() {
			if (output.isReady()) { blockedSince = 0; return true; }
			var now = clock.millis();
			if (blockedSince == 0) blockedSince = now;
			else if (now - blockedSince >= SLOW_CLIENT_MS) close("slow_client");
			return false;
		}
		private boolean send(String value) {
			var bytes = value.getBytes(StandardCharsets.UTF_8);
			if (bytes.length > MAX_BYTES) throw new IllegalStateException("Analysis frame batch exceeds its bounded transport buffer");
			try {
				output.write(bytes);
				output.flush();
				return true;
			} catch (IOException disconnected) {
				close("disconnected");
				return false;
			}
		}
		synchronized void signal(String type, String code, String reason) {
			if (closed) return;
			try {
				if (output.isReady()) send(frame(type, null, Map.of("code", code, "request_id", requestId)));
			} catch (IllegalStateException disconnected) {
				metrics.counter("offerflow.analysis.stream.closed", "reason", "disconnected").increment();
			} finally { close(reason); }
		}
		synchronized void close(String reason) {
			if (closed) return;
			closed = true;
			connections.remove(id, this);
			metrics.counter("offerflow.analysis.stream.closed", "reason", reason).increment();
			try { async.complete(); }
			catch (IllegalStateException alreadyCompleted) {
				log.atDebug().addKeyValue("event", "analysis_stream_completed").log("Analysis stream already completed");
			}
		}
		@Override public void onWritePossible() { submit(this); }
		@Override public void onError(Throwable error) { close("disconnected"); }
		@Override public void onComplete(AsyncEvent event) { close("complete"); }
		@Override public void onTimeout(AsyncEvent event) { close("timeout"); }
		@Override public void onError(AsyncEvent event) { close("disconnected"); }
		@Override public void onStartAsync(AsyncEvent event) { close("error"); }
	}
}
