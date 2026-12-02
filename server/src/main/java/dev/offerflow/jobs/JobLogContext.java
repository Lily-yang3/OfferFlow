package dev.offerflow.jobs;

import java.util.Map;
import org.slf4j.MDC;
import dev.offerflow.jobs.JobModels.Envelope;

// Keep correlation fields in MDC only; the structured encoder rejects duplicate key-value fields.
final class JobLogContext implements AutoCloseable {
	private final Map<String, String> previous = MDC.getCopyOfContextMap();

	JobLogContext(Envelope event) {
		MDC.put("request_id", event.requestId().toString());
		MDC.put("job_id", event.jobId().toString());
		MDC.put("step_id", event.stepId().toString());
		MDC.put("event_id", event.eventId().toString());
	}

	@Override
	public void close() {
		if (previous == null) MDC.clear(); else MDC.setContextMap(previous);
	}
}
