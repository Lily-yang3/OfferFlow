package dev.offerflow.agents;

import java.util.UUID;
import org.springframework.stereotype.Service;
import dev.offerflow.assets.*;
import dev.offerflow.common.AppException;

@Service
public class AgentReadAccess {
	private final AgentMapper agents;
	private final AssetMapper assets;
	public AgentReadAccess(AgentMapper agents, AssetMapper assets) { this.agents = agents; this.assets = assets; }
	public boolean visible(AgentModels.Row run) {
		if (run.redactedAt() != null) return false;
		for (var id : agents.assets(run.ownerId(), run.id())) {
			var source = assets.row(run.ownerId(), id);
			if (source == null || source.deleteRequestedAt() != null) return false;
		}
		return true;
	}
	public void readable(AgentModels.Row run) { if (!visible(run)) throw AppException.notFound(); }
	public AssetModels.Row asset(UUID owner, UUID id) {
		var row = assets.row(owner, id);
		if (row == null || row.deleteRequestedAt() != null) throw AppException.notFound();
		return row;
	}
}
