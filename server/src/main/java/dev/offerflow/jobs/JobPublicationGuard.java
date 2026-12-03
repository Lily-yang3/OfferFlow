package dev.offerflow.jobs;

public interface JobPublicationGuard {
	// Called in the completion transaction, before input/job/step locks.
	boolean lockAndValidate(JobModels.JobRow job, String result);
}
