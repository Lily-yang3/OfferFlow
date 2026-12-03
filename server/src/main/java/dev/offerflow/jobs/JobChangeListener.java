package dev.offerflow.jobs;

import java.util.UUID;

/** Synchronous observers join the mutation transaction; they must not acquire business locks or send I/O. */
public interface JobChangeListener {
	enum Change { STATE, DISPATCH, USAGE }
	void changed(UUID owner, UUID job, Change change);
}
