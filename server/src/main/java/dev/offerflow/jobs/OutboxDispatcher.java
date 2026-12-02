package dev.offerflow.jobs;

import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import dev.offerflow.jobs.JobModels.*;

public final class OutboxDispatcher {
	public enum Confirmation { CONFIRMED, UNKNOWN, NACKED, UNROUTABLE }
	public enum Outcome { NOT_CLAIMED, CONFIRMED, RETRY_OR_EXHAUSTED, STALE }
	@FunctionalInterface
	public interface Transport {
		// CONFIRMED requires publisher acknowledgement AND no mandatory return; it does not mean consumption completed.
		Confirmation publish(Envelope event);
	}
	private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
	private final OutboxService outbox;
	private final Transport transport;
	private final UUID publisher;

	public OutboxDispatcher(OutboxService outbox, Transport transport, UUID publisher) {
		this.outbox = Objects.requireNonNull(outbox);
		this.transport = Objects.requireNonNull(transport);
		this.publisher = Objects.requireNonNull(publisher);
	}

	public Outcome dispatch(UUID id) {
		outsideTransaction();
		var publication = outbox.claim(id, publisher);
		if (publication == null) return Outcome.NOT_CLAIMED;
		try (var trace = new JobLogContext(publication.event())) {
			try {
				var confirmation = Objects.requireNonNull(transport.publish(publication.event()), "Transport must report a confirmation outcome");
				var saved = confirmation == Confirmation.CONFIRMED ? outbox.confirmed(publication)
					: outbox.rejected(publication, PublishFailure.valueOf(confirmation.name()));
				var outcome = !saved ? Outcome.STALE : confirmation == Confirmation.CONFIRMED ? Outcome.CONFIRMED : Outcome.RETRY_OR_EXHAUSTED;
				log.atInfo().addKeyValue("event", "job_publication")
					.addKeyValue("confirmation", confirmation).addKeyValue("outcome", outcome).log("Job publication outcome");
				return outcome;
			} catch (RuntimeException failure) {
				log.atError().addKeyValue("event", "job_publication_failed")
					.addKeyValue("error_type", failure.getClass().getSimpleName())
					.log("Publication outcome could not be persisted; its durable lease must be recovered");
				throw failure;
			}
		}
	}

	static void outsideTransaction() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("Worker and transport execution must not run inside a business transaction");
		}
	}
}
