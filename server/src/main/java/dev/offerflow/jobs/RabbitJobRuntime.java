package dev.offerflow.jobs;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import com.rabbitmq.client.Connection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

public final class RabbitJobRuntime implements AutoCloseable {
	private static final Logger log = LoggerFactory.getLogger(RabbitJobRuntime.class);
	private final RabbitSettings settings;
	private final JobService jobs;
	private final OutboxService outbox;
	private final Map<String, JobWorker.Handler> handlers;
	private final JsonMapper json;
	private final Runnable readiness;
	private final CompletableFuture<Void> stopped = new CompletableFuture<>();
	private final AtomicBoolean closing = new AtomicBoolean();
	private final java.util.concurrent.ExecutorService consumerExecutor =
		Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("offerflow-job-consumer").factory());
	private final java.util.concurrent.ScheduledExecutorService pump =
		Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("offerflow-job-pump").factory());
	private volatile Connection connection;

	public RabbitJobRuntime(RabbitSettings settings, JobService jobs, OutboxService outbox,
			Map<String, JobWorker.Handler> handlers, JsonMapper json, Runnable readiness) {
		this.settings = settings; this.jobs = jobs; this.outbox = outbox; this.handlers = Map.copyOf(handlers); this.json = json;
		this.readiness = readiness;
	}

	public void run() {
		try {
			readiness.run();
			var factory = settings.connectionFactory();
			factory.setSharedExecutor(consumerExecutor);
			connection = factory.newConnection("offerflow-job-worker");
			connection.addShutdownListener(signal -> { if (!closing.get()) fail(signal); });
			var channel = connection.createChannel();
			channel.addShutdownListener(signal -> { if (!closing.get()) fail(signal); });
			RabbitTopology.declare(channel, settings);
			channel.basicQos(1);
			var worker = new JobWorker(jobs, handlers, UUID.randomUUID(), json);
			channel.basicConsume(settings.queue(), false, new RabbitConsumer(channel, worker, jobs, json, this::fail, readiness));
			var dispatcher = new OutboxDispatcher(outbox, new RabbitPublisher(settings, json), UUID.randomUUID());
			pump.scheduleWithFixedDelay(() -> tick(dispatcher), 0, 1, TimeUnit.SECONDS);
			if (handlers.isEmpty()) {
				log.atWarn().addKeyValue("event", "job_handlers_empty")
					.log("No processors are registered; submitted unknown steps will fail with UNSUPPORTED_STEP");
			}
			log.atInfo().addKeyValue("event", "job_runtime_ready").addKeyValue("handler_count", handlers.size())
				.log("Independent job worker and durable outbox dispatcher are ready");
			stopped.get();
		} catch (IOException | TimeoutException | ExecutionException | RuntimeException failure) {
			fail(failure);
			throw new IllegalStateException("Job worker stopped; inspect its structured failure event and restart explicitly after recovery");
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			log.atInfo().addKeyValue("event", "job_runtime_interrupted").log("Worker shutdown was requested");
		} finally {
			close();
		}
	}

	private void tick(OutboxDispatcher dispatcher) {
		if (closing.get()) return;
		try {
			readiness.run();
			for (var job : jobs.expiredJobs(25)) jobs.recover(job);
			for (var event : outbox.due(25)) {
				if (closing.get() || Thread.currentThread().isInterrupted()) return;
				dispatcher.dispatch(event);
			}
		} catch (RuntimeException failure) {
			fail(failure);
		}
	}

	private void fail(Throwable failure) {
		if (stopped.completeExceptionally(new IllegalStateException("Job runtime failure"))) {
			log.atError().addKeyValue("event", "job_runtime_failed")
				.addKeyValue("error_type", failure.getClass().getSimpleName())
				.log("Worker is stopping without acknowledging an uncertain delivery; explicit restart is required");
		}
	}

	@Override public void close() {
		if (!closing.compareAndSet(false, true)) return;
		stopped.complete(null);
		pump.shutdownNow();
		if (connection != null) connection.abort(1000);
		consumerExecutor.shutdownNow();
	}
}
