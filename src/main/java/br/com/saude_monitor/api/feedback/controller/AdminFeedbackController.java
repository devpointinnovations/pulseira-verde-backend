package br.com.saude_monitor.api.feedback.controller;

import br.com.saude_monitor.api.feedback.dto.ContagemFeedbacksResponse;
import br.com.saude_monitor.api.feedback.service.ContagemFeedbacksService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Endpoints administrativos de feedback (Épico 7 / Painel Admin — F-11), no namespace
 * {@code /api/v1/admin/**}, restrito a ADMIN no {@code SecurityConfig}. Devolve só agregados:
 * feedback individual nunca é exposto (RN-19).
 */
@RestController
@RequestMapping("/api/v1/admin/feedbacks")
@RequiredArgsConstructor
public class AdminFeedbackController {

    private final ContagemFeedbacksService contagemFeedbacksService;

    /** 🛡️ Total de feedbacks dos últimos 90 dias, para o card da visão geral do painel. */
    @GetMapping("/contagem")
    public ResponseEntity<ContagemFeedbacksResponse> contagem() {
        return ResponseEntity.ok(contagemFeedbacksService.ultimosNoventaDias());
    }
}
