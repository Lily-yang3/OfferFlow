package dev.offerflow.agents;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import dev.offerflow.assets.AssetMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.plans.PlanCleanup;
import dev.offerflow.agents.AgentModels.DerivedReference;

@Service
public class AgentCleanup {
	private final AgentMapper mapper;
	private final AssetMapper assets;
	private final JobMapper jobMapper;
	private final JobService jobs;
	private final PlanCleanup plans;
	private final AnalysisEvents events;
	public AgentCleanup(AgentMapper mapper, AssetMapper assets, JobMapper jobMapper, JobService jobs, PlanCleanup plans,
			AnalysisEvents events) {
		this.mapper = mapper; this.assets = assets; this.jobMapper = jobMapper; this.jobs = jobs; this.plans = plans; this.events = events;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void lockPlansForAsset(UUID owner) { plans.lockForAsset(owner); }

	@Transactional(readOnly = true)
	public List<DerivedReference> references(UUID owner, UUID asset) { return mapper.derived(owner, asset); }

	@Transactional(propagation = Propagation.MANDATORY)
	public void invalidateForAsset(UUID owner, UUID asset) {
		tombstone(owner, asset);
		for (var ref : mapper.derived(owner, asset)) {
			var input = jobMapper.inputForUpdate(owner, ref.jobInputId());
			if (input.available()) jobs.invalidateInput(owner, input.id(), input.revision());
		}
		for (var run : mapper.derived(owner, asset).stream().map(DerivedReference::runId).distinct().sorted().toList()) mapper.lock(owner, run);
		plans.invalidateForAsset(owner, asset);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void purgeForAsset(UUID owner, UUID asset) {
		invalidateForAsset(owner, asset);
		for (var run : mapper.derived(owner, asset).stream().map(DerivedReference::runId).distinct().sorted().toList()) {
			mapper.lock(owner, run);
			mapper.redactRun(owner, run, jobMapper.now());
			mapper.redactInputs(owner, run);
			mapper.redactActions(owner, run);
			mapper.redactReports(owner, run);
			mapper.unlinkRevisions(owner, run);
			events.purge(owner, run);
		}
		plans.purgeForAsset(owner, asset);
	}
	private void tombstone(UUID owner, UUID asset) {
		var original = assets.lock(owner, asset);
		if (original == null || original.deleteRequestedAt() == null) throw new IllegalStateException("Agent cleanup requires the owning asset tombstone transaction");
	}
}
