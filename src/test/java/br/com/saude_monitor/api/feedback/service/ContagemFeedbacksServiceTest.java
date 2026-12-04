package br.com.saude_monitor.api.feedback.service;

import br.com.saude_monitor.api.feedback.dto.ContagemFeedbacksResponse;
import br.com.saude_monitor.api.feedback.repository.FeedbackRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContagemFeedbacksServiceTest {

    private static final Instant AGORA = Instant.parse("2026-12-03T12:00:00Z");
    private static final Instant NOVENTA_DIAS_ANTES = Instant.parse("2026-09-04T12:00:00Z");

    private final FeedbackRepository repository = mock(FeedbackRepository.class);
    private final ContagemFeedbacksService service =
            new ContagemFeedbacksService(repository, Clock.fixed(AGORA, ZoneOffset.UTC));

    @Test
    void contaFeedbacksDosUltimosNoventaDiasAPartirDoRelogio() {
        when(repository.countByCriadoEmGreaterThanEqual(NOVENTA_DIAS_ANTES)).thenReturn(42L);

        ContagemFeedbacksResponse r = service.ultimosNoventaDias();

        assertThat(r.total()).isEqualTo(42L);
        assertThat(r.dias()).isEqualTo(90);
        assertThat(r.desde()).isEqualTo(NOVENTA_DIAS_ANTES);
        assertThat(r.ate()).isEqualTo(AGORA);
        verify(repository).countByCriadoEmGreaterThanEqual(NOVENTA_DIAS_ANTES);
    }

    @Test
    void semFeedbackNaJanelaDevolveZero() {
        assertThat(service.ultimosNoventaDias().total()).isZero();
    }
}
