package dev.offerflow.parsing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.ParsingModels.*;

public final class ParsingHandler implements JobWorker.Handler {
	private static final Logger log = LoggerFactory.getLogger(ParsingHandler.class);
	private final ParsingService parses;
	private final UsageBudgetService usage;
	private final ProviderAdapter provider;
	private final JsonMapper json;
	public ParsingHandler(ParsingService parses, UsageBudgetService usage, ProviderAdapter provider, JsonMapper json) {
		this.parses = parses; this.usage = usage; this.provider = provider; this.json = json;
	}

	@Override public String execute(JobModels.Lease lease) {
		try { return executeWithSlot(lease); }
		catch (UsageBudgetService.CapacityUnavailable limited) {
			throw failed(lease, new ParsingFailure(Problem.RATE_LIMITED));
		} finally { usage.release(lease); }
	}

	private String executeWithSlot(JobModels.Lease lease) {
		Prepared prepared;
		try { prepared = parses.prepare(lease); }
		catch (ParsingFailure failure) { throw failed(lease, failure); }
		var reservation = prepared.reservation();
		ProviderResult response;
		try { response = provider.parse(prepared.source().media(), prepared.source().row().scenario(), prepared.attempt()); }
		catch (ParsingFailure failure) {
			if (failure.problem() == Problem.RATE_LIMITED) usage.settle(reservation, 0, failure.problem());
			else usage.unknown(reservation, failure.problem());
			throw failed(lease, failure);
		}
		if (response == null || response.units() == null || response.units() < 0 || response.units() > reservation.maximumUnits()) {
			usage.unknown(reservation, Problem.INVALID_RESPONSE);
			throw failed(lease, new ParsingFailure(Problem.INVALID_RESPONSE));
		}
		String result;
		try {
			var source = prepared.source();
			var segments = TranscriptAssembler.assemble(source.media(), response);
			result = json.writeValueAsString(new Result(source.row().id(), source.row().assetId(), source.row().sourceSha256(),
				source.row().processorVersion(), true, reservation.id(), segments));
			if (result.length() > 20000) throw new ParsingFailure(Problem.INVALID_RESPONSE);
		} catch (ParsingFailure failure) {
			usage.settle(reservation, response.units(), failure.problem());
			throw failed(lease, failure);
		}
		usage.settle(reservation, response.units(), null);
		log.atInfo().addKeyValue("event", "material_parse_prepared").addKeyValue("mode", "DEMO")
			.addKeyValue("processor_version", DemoProvider.VERSION).log("Synthetic result prepared; job completion must still accept its lease");
		return result;
	}

	private JobWorker.WorkFailure failed(JobModels.Lease lease, ParsingFailure failure) {
		var current = parses.failure(lease, failure.problem());
		log.atWarn().addKeyValue("event", "material_parse_failed").addKeyValue("mode", "DEMO")
			.addKeyValue("error_code", failure.problem()).addKeyValue("current_lease", current)
			.log("Synthetic parsing did not produce a publishable result");
		return new JobWorker.WorkFailure(failure.jobFailure());
	}
}
