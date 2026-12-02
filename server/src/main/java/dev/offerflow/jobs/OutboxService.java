package dev.offerflow.jobs;

import java.util.List;
import java.util.UUID;
import jakarta.validation.constraints.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import dev.offerflow.common.AppException;
import dev.offerflow.jobs.JobModels.*;

@Service
@Validated
@Transactional(isolation = Isolation.READ_COMMITTED)
public class OutboxService {
	private final JobMapper mapper;
	public OutboxService(JobMapper mapper) { this.mapper = mapper; }

	@Transactional(readOnly = true)
	public List<UUID> due(@Min(1) @Max(100) int limit) { return mapper.duePublications(limit); }

	public Publication claim(@NotNull UUID id, @NotNull UUID publisher) {
		var row = mapper.outboxForUpdate(id);
		if (row == null) throw AppException.notFound();
		var now = mapper.now();
		if (row.state() == PublishState.PUBLISHED || row.state() == PublishState.FAILED || row.availableAt().isAfter(now)
				|| (row.state() == PublishState.PUBLISHING && row.leaseUntil().isAfter(now))) return null;
		if (row.publishAttempts() == row.publishLimit()) {
			changed(mapper.publicationState(row, PublishState.FAILED, null, PublishFailure.LEASE_EXPIRED, now));
			return null;
		}
		changed(mapper.claimPublication(row, publisher, now.plus(JobRules.LEASE), now));
		return new Publication(mapper.envelope(id), publisher, row.generation() + 1);
	}

	public boolean confirmed(@NotNull Publication publication) { return finish(publication, null); }
	public boolean rejected(@NotNull Publication publication, @NotNull PublishFailure failure) { return finish(publication, failure); }

	private boolean finish(Publication publication, PublishFailure failure) {
		var row = mapper.outboxForUpdate(publication.event().eventId());
		if (row == null) throw AppException.notFound();
		var now = mapper.now();
		if (row.state() != PublishState.PUBLISHING || row.generation() != publication.generation()
				|| !publication.publisherId().equals(row.publisherId()) || !row.leaseUntil().isAfter(now)) return false;
		if (!publication.event().equals(mapper.envelope(row.id()))) throw new IllegalArgumentException("Invalid outbox envelope");
		var state = failure == null ? PublishState.PUBLISHED
			: row.publishAttempts() < row.publishLimit() ? PublishState.PENDING : PublishState.FAILED;
		var windowAttempt = row.publishAttempts() - (row.publishLimit() - JobRules.MAX_PUBLICATIONS);
		changed(mapper.publicationState(row, state, state == PublishState.PENDING ? now.plus(JobRules.backoff(windowAttempt)) : null, failure, now));
		return true;
	}

	private static void changed(int count) { if (count != 1) throw AppException.conflict(); }
}
