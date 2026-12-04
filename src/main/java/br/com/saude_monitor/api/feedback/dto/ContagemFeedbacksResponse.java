package br.com.saude_monitor.api.feedback.dto;

import java.time.Instant;

/**
 * Total de feedbacks recebidos numa janela recente, para o painel administrativo (F-11).
 * Só o número agregado: nenhum feedback individual sai daqui (RN-19).
 *
 * @param total quantidade de feedbacks criados na janela
 * @param dias  tamanho da janela em dias
 * @param desde início da janela (inclusivo)
 * @param ate   instante da contagem
 */
public record ContagemFeedbacksResponse(long total, int dias, Instant desde, Instant ate) {
}
