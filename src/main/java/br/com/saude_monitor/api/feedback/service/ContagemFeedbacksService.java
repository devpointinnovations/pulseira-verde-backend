package br.com.saude_monitor.api.feedback.service;

import br.com.saude_monitor.api.feedback.dto.ContagemFeedbacksResponse;
import br.com.saude_monitor.api.feedback.repository.FeedbackRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** Contagem de feedbacks recentes para a visão geral do painel administrativo (F-11). */
@Service
public class ContagemFeedbacksService {

    /** Mesma janela dos indicadores dos hospitais (RN-14): últimos 90 dias. */
    public static final int DIAS_JANELA = 90;

    private final FeedbackRepository feedbackRepository;
    private final Clock clock;

    @Autowired
    public ContagemFeedbacksService(FeedbackRepository feedbackRepository) {
        this(feedbackRepository, Clock.systemUTC());
    }

    ContagemFeedbacksService(FeedbackRepository feedbackRepository, Clock clock) {
        this.feedbackRepository = feedbackRepository;
        this.clock = clock;
    }

    /** Feedbacks criados nos últimos {@value #DIAS_JANELA} dias, de todos os hospitais. */
    public ContagemFeedbacksResponse ultimosNoventaDias() {
        Instant ate = clock.instant();
        Instant desde = ate.minus(Duration.ofDays(DIAS_JANELA));
        long total = feedbackRepository.countByCriadoEmGreaterThanEqual(desde);
        return new ContagemFeedbacksResponse(total, DIAS_JANELA, desde, ate);
    }
}
