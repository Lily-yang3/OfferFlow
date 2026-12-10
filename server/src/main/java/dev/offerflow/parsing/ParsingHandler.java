package dev.offerflow.parsing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.jobs.*;
import dev.offerflow.parsing.ParsingModels.*;
import dev.offerflow.providers.*;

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
		var source = prepared.source();
		var selected = ProviderChoice.parsing(source.row().processorVersion());
		var real = selected != ProviderChoice.DEMO;
		var local = selected == ProviderChoice.LOCAL_ASR;
		var call = real ? new ProviderCall(OpenAiSettings.CALL_MILLIS, () -> parses.fence(lease, source)) : null;
		ProviderResult response;
		try {
			response = real ? provider.parse(source, prepared.attempt(), call)
				: provider.parse(source.media(), source.row().scenario(), prepared.attempt());
		}
		catch (ProviderFailure failure) {
			var charged = real ? call.failureCharge(failure.chargedMicros()) : failure.chargedMicros();
			if (charged != null) usage.settle(reservation, charged, problem(failure));
			else usage.unknown(reservation, problem(failure));
			throw failed(lease, new ParsingFailure(problem(failure)));
		}
		catch (ParsingFailure failure) {
			var charged = real ? call.failureCharge(null) : failure.problem() == Problem.RATE_LIMITED ? 0L : null;
			if (charged != null) usage.settle(reservation, charged, failure.problem());
			else usage.unknown(reservation, failure.problem());
			throw failed(lease, failure);
		}
		if (response == null || (response.units() == null ? !real : response.units() < 0 || response.units() > reservation.maximumUnits())) {
			usage.unknown(reservation, Problem.INVALID_RESPONSE);
			throw failed(lease, new ParsingFailure(Problem.INVALID_RESPONSE));
		}
		String result;
		try {
			if (local) {
				if (!Long.valueOf(0).equals(response.units())) throw new ParsingFailure(Problem.INVALID_RESPONSE);
				LocalAsrProvider.validateRecognition(response.localRecognition(), source.quote(), json);
			} else if (response.localRecognition() != null) throw new ParsingFailure(Problem.INVALID_RESPONSE);
			var segments = local ? TranscriptAssembler.localAudio(source.media(), response)
				: real ? TranscriptAssembler.unlocated(response) : TranscriptAssembler.assemble(source.media(), response);
			result = json.writeValueAsString(new Result(source.row().id(), source.row().assetId(), source.row().sourceSha256(),
				source.row().processorVersion(), source.quote().simulated(), reservation.id(), segments, response.localRecognition()));
			if (result.length() > 20000) throw new ParsingFailure(Problem.INVALID_RESPONSE);
		} catch (ProviderFailure failure) {
			usage.settle(reservation, 0, problem(failure));
			throw failed(lease, new ParsingFailure(problem(failure)));
		} catch (ParsingFailure failure) {
			if (local) usage.settle(reservation, 0, failure.problem());
			else if (response.units() == null) usage.unknown(reservation, failure.problem());
			else usage.settle(reservation, response.units(), failure.problem());
			throw failed(lease, failure);
		}
		if (response.units() == null) usage.unknown(reservation, Problem.USAGE_UNAVAILABLE);
		else usage.settle(reservation, response.units(), null);
		if (real) {
			try { parses.fence(lease, source); }
			catch (ProviderFailure unavailable) { throw failed(lease, new ParsingFailure(problem(unavailable))); }
		}
		log.atInfo().addKeyValue("event", "material_parse_prepared").addKeyValue("simulated", source.quote().simulated())
			.addKeyValue("processor_version", source.row().processorVersion()).log("Result prepared; job completion must still accept its lease");
		return result;
	}

	private JobWorker.WorkFailure failed(JobModels.Lease lease, ParsingFailure failure) {
		var current = parses.failure(lease, failure.problem());
		log.atWarn().addKeyValue("event", "material_parse_failed")
			.addKeyValue("error_code", failure.problem()).addKeyValue("current_lease", current)
			.log("Parsing did not produce a publishable result");
		return new JobWorker.WorkFailure(failure.jobFailure());
	}
	static Problem problem(ProviderFailure failure) {
		return switch (failure.problem()) {
			case DISABLED -> Problem.PROVIDER_DISABLED;
			default -> Problem.valueOf(failure.problem().name());
		};
	}
}
