package dev.offerflow.applications;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;
import dev.offerflow.common.AppException;
import dev.offerflow.common.IdempotencyMapper;
import dev.offerflow.common.IdempotencyMapper.Replay;
import dev.offerflow.calendar.CalendarService;
import dev.offerflow.applications.ApplicationModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ApplicationServiceTest {
	@Mock ApplicationMapper mapper;
	@Mock CalendarService calendar;
	@Mock IdempotencyMapper idempotency;
	ApplicationService service;
	final UUID owner = UUID.randomUUID();
	final UUID id = UUID.randomUUID();
	final Instant now = Instant.parse("2026-01-01T12:00:00Z");

	@BeforeEach
	void setUp() {
		service = new ApplicationService(mapper, Clock.fixed(now, ZoneOffset.UTC), new JsonMapper(), calendar, idempotency);
	}

	@Test
	void missingOwnershipStopsAllWrites() {
		assertThatThrownBy(() -> service.changeStage(owner, id, new ChangeStage(Stage.OFFER, 0L)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
		verify(mapper).findOwned(owner, id);
		verifyNoMoreInteractions(mapper);
	}

	@Test
	void guessedFutureVersionCannotDeriveANewMaterialRevisionFromAnOlderRead() {
		when(mapper.findOwned(owner, id)).thenReturn(application(0, 1));
		assertThatThrownBy(() -> service.addMaterials(owner, id, new AddMaterials(1L, "new jd", "new resume")))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
		verify(mapper).findOwned(owner, id);
		verifyNoMoreInteractions(mapper);
	}

	@Test
	void losesTheCompareAndSwapWithoutPublishingMaterials() {
		when(mapper.findOwned(owner, id)).thenReturn(application(0, 1));
		assertThatThrownBy(() -> service.addMaterials(owner, id, new AddMaterials(0L, "new jd", "new resume")))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT));
		verify(mapper).reserveVersion(owner, id, 0, 1, now);
		verify(mapper, never()).insertJd(any(), any(), anyString(), any());
		verify(mapper, never()).insertResume(any(), any(), anyString(), any());
	}

	@Test
	void appendsANewPairOfSnapshotsAtTheReservedRevision() {
		when(mapper.findOwned(owner, id)).thenReturn(application(0, 1), application(1, 2));
		when(mapper.reserveVersion(owner, id, 0, 1, now)).thenReturn(1);
		assertThat(service.addMaterials(owner, id, new AddMaterials(0L, "new jd", "new resume")).materialRevision()).isEqualTo(2);
		var jd = org.mockito.ArgumentCaptor.forClass(UUID.class);
		var resume = org.mockito.ArgumentCaptor.forClass(UUID.class);
		verify(mapper).insertJd(eq(owner), jd.capture(), eq("new jd"), eq(now));
		verify(mapper).insertResume(eq(owner), resume.capture(), eq("new resume"), eq(now));
		assertThat(jd.getValue()).isNotEqualTo(resume.getValue());
		verify(mapper).insertMaterials(owner, id, 2, jd.getValue(), resume.getValue(), now);
	}

	@Test
	void completedIdempotentReplayReturnsOriginalIdButChangedContentConflicts() {
		var key = UUID.randomUUID();
		var storedHash = new AtomicReference<String>();
		var storedResult = new AtomicReference<UUID>();
		doAnswer(call -> {
			if (storedHash.get() != null) throw new DuplicateKeyException("already claimed");
			storedHash.set(call.getArgument(3, String.class));
			storedResult.set(call.getArgument(4, UUID.class));
			return null;
		}).when(idempotency).claim(eq(owner), eq("CREATE_APPLICATION"), eq(key), anyString(), any(UUID.class), eq(now));
		when(idempotency.replay(owner, "CREATE_APPLICATION", key)).thenAnswer(call -> new Replay(storedHash.get(), storedResult.get()));
		var input = new CreateApplication("Synthetic company", "Backend intern", null, null, Stage.SAVED, "", "", null);
		var created = service.create(owner, key, input);
		assertThat(service.create(owner, key, input)).isEqualTo(created);
		assertThatThrownBy(() -> service.create(owner, key,
			new CreateApplication("Different company", "Backend intern", null, null, Stage.SAVED, "", "", null)))
			.isInstanceOfSatisfying(AppException.class, error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
		verify(mapper, times(1)).insert(eq(owner), any(), any(), eq(now));
		verify(mapper, times(1)).insertMaterials(eq(owner), any(), eq(1), any(), any(), eq(now));
	}

	@Test
	void unchangedStageDoesNotInventAChangeOrConsumeAVersion() {
		var current = application(0, 1);
		when(mapper.findOwned(owner, id)).thenReturn(current);
		assertThat(service.changeStage(owner, id, new ChangeStage(Stage.SAVED, 0L))).isEqualTo(current);
		verify(mapper).findOwned(owner, id);
		verifyNoMoreInteractions(mapper);
	}

	private ApplicationView application(long version, int revision) {
		return new ApplicationView(id, "Synthetic company", "Backend intern", null, null, Stage.SAVED, version, revision, now, now, null);
	}
}
