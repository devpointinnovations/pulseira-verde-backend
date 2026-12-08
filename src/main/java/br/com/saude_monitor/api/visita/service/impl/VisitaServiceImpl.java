package br.com.saude_monitor.api.visita.service.impl;

import br.com.saude_monitor.api.config.exception.AcessoNegadoException;
import br.com.saude_monitor.api.config.exception.ConflitoException;
import br.com.saude_monitor.api.config.exception.NaoAutorizadoException;
import br.com.saude_monitor.api.config.exception.RecursoNaoEncontradoException;
import br.com.saude_monitor.api.config.exception.ValidacaoNegocioException;
import br.com.saude_monitor.api.hospital.dto.HospitalNoPonto;
import br.com.saude_monitor.api.hospital.dto.HospitalResumo;
import br.com.saude_monitor.api.hospital.dto.PageResponse;
import br.com.saude_monitor.api.hospital.service.HospitalConsulta;
import br.com.saude_monitor.api.visita.document.OrigemVisita;
import br.com.saude_monitor.api.visita.document.PontoAmostralDocument;
import br.com.saude_monitor.api.visita.document.StatusVisita;
import br.com.saude_monitor.api.visita.document.TipoPermanencia;
import br.com.saude_monitor.api.visita.document.VisitaDocument;
import br.com.saude_monitor.api.visita.dto.CandidatoGeofence;
import br.com.saude_monitor.api.visita.dto.CheckinRequest;
import br.com.saude_monitor.api.visita.dto.CheckinResponse;
import br.com.saude_monitor.api.visita.dto.CheckoutRequest;
import br.com.saude_monitor.api.visita.dto.CheckoutResponse;
import br.com.saude_monitor.api.visita.dto.HeartbeatResponse;
import br.com.saude_monitor.api.visita.dto.PosicaoDto;
import br.com.saude_monitor.api.visita.dto.TipoPermanenciaRequest;
import br.com.saude_monitor.api.visita.dto.TrocaHospitalRequest;
import br.com.saude_monitor.api.visita.dto.TipoPermanenciaResponse;
import br.com.saude_monitor.api.visita.dto.VisitaAtivaResponse;
import br.com.saude_monitor.api.visita.dto.VisitaResponse;
import br.com.saude_monitor.api.visita.repository.VisitaRepository;
import br.com.saude_monitor.api.visita.seed.VisitaAtivaUnicaRunner;
import br.com.saude_monitor.api.visita.service.ConflitoGeofenceException;
import br.com.saude_monitor.api.visita.service.ResolucaoGeofence;
import br.com.saude_monitor.api.visita.service.PresencaVisita;
import br.com.saude_monitor.api.visita.service.VisitaDono;
import br.com.saude_monitor.api.visita.service.VisitaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.geo.GeoJsonPoint;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Implementação do serviço de visitas (Épico 02 — Detecção de Visitas/Geofence).
 *
 * <p>Responsabilidades: check-in (com validação {@code $geoIntersects} e resolução de
 * conflito de geofences sobrepostos — E2-04/RN-05), checkout, heartbeat (E2-09/RN-23),
 * sinalização de tipo de permanência (E2-10/RN-24) e o job de expiração (E2-03/RN-04).</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VisitaServiceImpl implements VisitaService {

    /** Janela sem heartbeat a partir da qual a visita é marcada SUSPEITA (RN-23). */
    private static final Duration LIMITE_SUSPEITA = Duration.ofHours(2);
    /** Janela sem heartbeat a partir da qual a visita é expirada (RN-04). */
    private static final Duration LIMITE_EXPIRACAO = Duration.ofHours(24);
    /** Duração mínima de visita ativa para habilitar a sinalização de tipo de permanência (RN-24). */
    private static final Duration LIMITE_TIPO_PERMANENCIA = Duration.ofHours(12);
    /** Diferença de distância (m) abaixo da qual dois geofences sobrepostos são considerados empate (E2-04/RN-05). */
    private static final double LIMITE_EMPATE_METROS = 10.0;
    /**
     * Janela sem sinal (heartbeat ou posição) a partir da qual a visita é encerrada como
     * GPS_INTERROMPIDO (RN-06/E2-05). Era 10 min, menor que o intervalo do heartbeat do app
     * (30 min, RN-23): quase toda visita longa caía aqui com duração de poucos minutos
     * (Auditoria Técnica v4.0, decisão do PO de 05/10/2026). 45 min cobre um heartbeat
     * perdido e o ciclo de 15 min deste job.
     */
    private static final Duration LIMITE_GPS_INTERROMPIDO = Duration.ofMinutes(45);
    /**
     * Idade máxima aceita para o {@code ocorridoEm} informado pelo aplicativo (OPS-05).
     * É a mesma janela em que a visita expira por falta de sinal de vida (RN-04): um evento
     * mais antigo que isso não reconstrói nada, só criaria registro sem correspondência.
     */
    private static final Duration LIMITE_EVENTO_OFFLINE = Duration.ofHours(24);
    /** Folga para relógio adiantado do aparelho antes de descartar um {@code ocorridoEm} futuro. */
    private static final Duration TOLERANCIA_RELOGIO = Duration.ofMinutes(5);

    /** Máximo de pontos de GPS guardados numa visita aberta (ARQ-04); os mais antigos saem. */
    static final int LIMITE_PONTOS_AMOSTRAIS = 50;

    /** Campos de {@code visitas} usados nas atualizações atômicas (MongoTemplate). */
    private static final String CAMPO_ID = "_id";
    private static final String CAMPO_STATUS = "status";
    private static final String CAMPO_SAIDA = "saida";
    private static final String CAMPO_DURACAO = "duracaoMinutos";
    private static final String CAMPO_ULTIMO_HEARTBEAT = "ultimoHeartbeat";
    private static final String CAMPO_PONTOS_AMOSTRAIS = "pontosAmostrais";
    private static final String CAMPO_USUARIO = "usuarioId";
    private static final String CAMPO_DISPOSITIVO = "dispositivoId";
    private static final String CAMPO_PROCESSADO_EM = "processadoEm";
    private static final String CAMPO_ENCERRADA_SEM_SINAL = "encerradaSemSinal";
    private static final String CAMPO_ENCERRAMENTO_MANUAL = "encerramentoManual";

    private static final List<StatusVisita> STATUS_ATIVOS = StatusVisita.ATIVOS;

    private final VisitaRepository visitaRepository;
    private final HospitalConsulta hospitalConsulta;
    private final MongoTemplate mongoTemplate;

    @Override
    public CheckinResponse checkin(CheckinRequest request, String usuarioId) {
        if ((usuarioId == null || usuarioId.isBlank())
                && (request.dispositivoId() == null || request.dispositivoId().isBlank())) {
            throw new ValidacaoNegocioException(
                    "É necessário estar autenticado ou informar dispositivoId para check-in anônimo.");
        }

        ResolucaoGeofence resolucao = request.origem() == OrigemVisita.GEOFENCE
                ? resolverHospitalPorGeofence(request)
                : new ResolucaoGeofence(exigirHospitalAtivo(request.hospitalId()), List.of());
        String hospitalId = resolucao.hospitalId();

        VisitaDocument existente = buscarVisitaAtiva(usuarioId, request.dispositivoId());
        if (existente != null) {
            return responderVisitaJaAtiva(existente, hospitalId);
        }

        Instant agora = Instant.now();
        // A entrada é o momento do evento (que pode ter ficado na fila offline, OPS-05);
        // `criadoEm` e o heartbeat são do recebimento, porque é agora que o servidor soube.
        Instant entrada = resolverMomento(request.ocorridoEm(), agora);
        VisitaDocument.VisitaDocumentBuilder builder = VisitaDocument.builder()
                .usuarioId(usuarioId)
                .dispositivoId(request.dispositivoId())
                .hospitalId(hospitalId)
                .entrada(entrada)
                .status(StatusVisita.EM_ATENDIMENTO)
                .tipoPermanencia(TipoPermanencia.ATENDIMENTO)
                .ultimoHeartbeat(agora)
                .origem(request.origem())
                .hospitaisAlternativos(resolucao.alternativas().stream().map(CandidatoGeofence::hospitalId).toList())
                .criadoEm(agora)
                // SEG-01: o GEOFENCE já validou a posição acima; o MANUAL continua aceito em
                // qualquer lugar, mas só conta no indicador se a posição estiver no hospital.
                .presencaComprovada(PresencaVisita.isComprovadaNoCheckin(
                        request.origem() == OrigemVisita.GEOFENCE || isPosicaoNoHospital(hospitalId, request.posicao()),
                        entrada, agora));

        if (request.posicao() != null) {
            builder.pontosAmostrais(List.of(toPontoAmostral(request.posicao(), entrada)));
            builder.ultimaPosicaoEm(entrada);
        }

        VisitaDocument salva;
        try {
            salva = visitaRepository.save(builder.build());
        } catch (DuplicateKeyException corrida) {
            if (!isViolacaoDeVisitaAtivaUnica(corrida)) {
                throw corrida;
            }
            // Outro check-in da mesma pessoa (geofence, fila offline, toque manual) gravou
            // primeiro: o índice único parcial de visita ativa barrou este (R2 da auditoria
            // de 23/11/2026). Responde como a idempotência acima, com a visita que venceu.
            VisitaDocument vencedora = buscarVisitaAtiva(usuarioId, request.dispositivoId());
            if (vencedora == null) {
                throw new ConflitoException("Check-in simultâneo em andamento. Tente novamente.");
            }
            return responderVisitaJaAtiva(vencedora, hospitalId);
        }
        // Sem ids nem posição (LGPD): o atraso entre a entrada e o recebimento mostra se o app
        // confirmou na hora (RN-01, ~2 min) ou só quando foi aberto (teste de campo de 07/12/2026).
        log.info("[Visita] Check-in criado: origem={}, horaDoAparelho={}, atrasoSegundos={}, alternativas={}",
                request.origem(), !entrada.equals(agora), Duration.between(entrada, agora).toSeconds(),
                resolucao.alternativas().size());
        return CheckinResponse.builder()
                .id(salva.getId())
                .hospitalId(salva.getHospitalId())
                .entrada(salva.getEntrada())
                .status(salva.getStatus())
                .criado(true)
                .alternativas(resolucao.alternativas())
                .build();
    }

    private static boolean isViolacaoDeVisitaAtivaUnica(DuplicateKeyException e) {
        String mensagem = String.valueOf(e.getMessage());
        return mensagem.contains(VisitaAtivaUnicaRunner.INDICE_USUARIO)
                || mensagem.contains(VisitaAtivaUnicaRunner.INDICE_DISPOSITIVO);
    }

    private VisitaDocument buscarVisitaAtiva(String usuarioId, String dispositivoId) {
        return (usuarioId != null
                ? visitaRepository.findFirstByUsuarioIdAndStatusInOrderByEntradaDesc(usuarioId, STATUS_ATIVOS)
                : visitaRepository.findFirstByDispositivoIdAndStatusInOrderByEntradaDesc(dispositivoId, STATUS_ATIVOS))
                .orElse(null);
    }

    /** Idempotência (RN-03/§3.3): visita ativa no mesmo hospital volta como está (HTTP 200); em outro, 409. */
    private static CheckinResponse responderVisitaJaAtiva(VisitaDocument existente, String hospitalId) {
        if (!existente.getHospitalId().equals(hospitalId)) {
            throw new ConflitoException(
                    "Você já possui um check-in ativo em outro hospital. Finalize-o antes de iniciar uma nova visita.");
        }
        return respostaDaVisita(existente);
    }

    @Override
    public CheckinResponse trocarHospital(String id, TrocaHospitalRequest request, String usuarioId) {
        VisitaDocument visita = obterVisitaAtivaDoDono(id, usuarioId, request.dispositivoId());
        String novo = request.hospitalId();

        if (visita.getHospitalId().equals(novo)) {
            return respostaDaVisita(visita);
        }
        List<String> alternativos = visita.getHospitaisAlternativos() == null ? List.of() : visita.getHospitaisAlternativos();
        if (!alternativos.contains(novo)) {
            throw new ValidacaoNegocioException("A visita só pode ser trocada para um hospital que continha o local do check-in.");
        }
        exigirHospitalAtivo(novo);

        // O hospital anterior passa a ser alternativa, para a pessoa poder voltar atrás.
        List<String> restantes = new ArrayList<>(alternativos);
        restantes.remove(novo);
        restantes.add(visita.getHospitalId());
        Update update = new Update()
                .set("hospitalId", novo)
                .set("hospitaisAlternativos", restantes);
        return respostaDaVisita(atualizarSeAtiva(id, update));
    }

    private static CheckinResponse respostaDaVisita(VisitaDocument visita) {
        return CheckinResponse.builder()
                .id(visita.getId())
                .hospitalId(visita.getHospitalId())
                .entrada(visita.getEntrada())
                .status(visita.getStatus())
                .criado(false)
                .alternativas(List.of())
                .build();
    }

    @Override
    public CheckoutResponse checkout(String id, CheckoutRequest request, String usuarioId) {
        VisitaDocument visita = obterVisitaDoDono(id, usuarioId, request.dispositivoId());
        Instant agora = Instant.now();
        if (isCheckoutAtrasadoDeVisitaSemSinal(visita, request, agora)) {
            return corrigirSaidaDeVisitaSemSinal(visita, request, agora);
        }
        exigirVisitaAtiva(visita);

        boolean gpsIndisponivel = Boolean.TRUE.equals(request.gpsIndisponivel());

        Instant saida = resolverSaida(visita, request.ocorridoEm(), agora);

        Update update = new Update()
                .set(CAMPO_SAIDA, saida)
                .set(CAMPO_DURACAO, (int) Duration.between(visita.getEntrada(), saida).toMinutes())
                .set(CAMPO_STATUS, gpsIndisponivel ? StatusVisita.GPS_INTERROMPIDO : StatusVisita.FINALIZADA)
                // `agora` (write time), não `saida` (business time — pode ser retroativo via
                // `ocorridoEm` da fila offline, OPS-05): é o que `recalcularPendentes` usa para
                // saber "isso mudou desde a última varredura", achado do code-review de 09/09/2026.
                .set(CAMPO_PROCESSADO_EM, agora);
        if (Boolean.TRUE.equals(request.encerramentoManual())) {
            update.set(CAMPO_ENCERRAMENTO_MANUAL, true);
        }
        if (request.posicao() != null) {
            update.set("ultimaPosicaoEm", saida);
        }
        apagarPontos(update);

        VisitaDocument salva = atualizarSeAtiva(id, update);
        log.info("[Visita] Checkout: horaDoAparelho={}, atrasoSegundos={}, duracaoMinutos={}, status={}",
                !saida.equals(agora), Duration.between(saida, agora).toSeconds(), salva.getDuracaoMinutos(),
                salva.getStatus());
        return CheckoutResponse.builder()
                .id(salva.getId())
                .saida(salva.getSaida())
                .duracaoMinutos(salva.getDuracaoMinutos())
                .status(salva.getStatus())
                .encerramentoManual(salva.isEncerramentoManual())
                .build();
    }

    @Override
    public HeartbeatResponse heartbeat(String id, String usuarioId, String dispositivoId, PosicaoDto posicao) {
        // Update atômico condicionado à visita estar ativa e ser de quem chama (ARQ-04): o `save()` do
        // documento inteiro regravava todos os pontos a cada heartbeat e podia desfazer um
        // encerramento feito pelo job no meio do caminho (mesmo padrão do M-007).
        Instant agora = Instant.now();
        Update update = new Update()
                .set(CAMPO_ULTIMO_HEARTBEAT, agora)
                // SUSPEITA volta a EM_ATENDIMENTO com o sinal de vida (RN-23).
                .set(CAMPO_STATUS, StatusVisita.EM_ATENDIMENTO);
        if (posicao != null) {
            update.set("ultimaPosicaoEm", agora);
            // `$push` com `$slice`: a lista guarda só os pontos mais recentes, e o documento
            // deixa de crescer sem limite numa espera longa (~144 pontos em 24h).
            update.push(CAMPO_PONTOS_AMOSTRAIS).slice(-LIMITE_PONTOS_AMOSTRAIS).each(toPontoAmostral(posicao, agora));
        }

        // Um acesso ao banco no caminho feliz (o heartbeat é a rota mais frequente). Só quando
        // nada é atualizado a visita é lida, para responder 404, 403 ou 409 como antes.
        Criteria criteria = Criteria.where(CAMPO_ID).is(id).and(CAMPO_STATUS).in(STATUS_ATIVOS)
                .andOperator(criarCriterioDeDono(usuarioId, dispositivoId));
        VisitaDocument salva = mongoTemplate.findAndModify(new Query(criteria), update,
                FindAndModifyOptions.options().returnNew(true), VisitaDocument.class);
        if (salva == null) {
            obterVisitaAtivaDoDono(id, usuarioId, dispositivoId);
            throw new ConflitoException("Visita já encerrada.");
        }
        return new HeartbeatResponse(salva.getStatus(), salva.getUltimoHeartbeat());
    }

    @Override
    public TipoPermanenciaResponse sinalizarTipoPermanencia(String id, TipoPermanenciaRequest request, String usuarioId) {
        VisitaDocument visita = obterVisitaAtivaDoDono(id, usuarioId, request.dispositivoId());

        if (request.tipoPermanencia() == TipoPermanencia.ATENDIMENTO) {
            throw new ValidacaoNegocioException("tipoPermanencia deve ser OBSERVACAO ou INTERNACAO.");
        }
        if (Duration.between(visita.getEntrada(), Instant.now()).compareTo(LIMITE_TIPO_PERMANENCIA) < 0) {
            throw new ValidacaoNegocioException(
                    "A sinalização de tipo de permanência só é permitida após 12h de visita ativa.");
        }

        // Update atômico, como no heartbeat (ARQ-04): o `save()` do documento lido podia
        // reabrir uma visita que o job acabou de encerrar e devolver os pontos já apagados.
        VisitaDocument salva = atualizarSeAtiva(id, new Update().set("tipoPermanencia", request.tipoPermanencia()));
        return new TipoPermanenciaResponse(salva.getTipoPermanencia());
    }

    @Override
    public VisitaAtivaResponse buscarAtiva(String usuarioId, String dispositivoId) {
        // Modo anônimo (sem login, §3.3): identifica a visita ativa pelo dispositivo.
        if ((usuarioId == null || usuarioId.isBlank()) && dispositivoId != null && !dispositivoId.isBlank()) {
            return visitaRepository.findFirstByDispositivoIdAndStatusInOrderByEntradaDesc(
                            dispositivoId, STATUS_ATIVOS)
                    .map(this::toResponse)
                    .map(VisitaAtivaResponse::new)
                    .orElse(new VisitaAtivaResponse(null));
        }

        String uid = exigirUsuario(usuarioId);
        return visitaRepository.findFirstByUsuarioIdAndStatusInOrderByEntradaDesc(uid, STATUS_ATIVOS)
                .map(this::toResponse)
                .map(VisitaAtivaResponse::new)
                .orElse(new VisitaAtivaResponse(null));
    }

    @Override
    public PageResponse<VisitaResponse> historico(String usuarioId, int page, int size) {
        String uid = exigirUsuario(usuarioId);
        Page<VisitaDocument> resultado = visitaRepository.findByUsuarioIdOrderByEntradaDesc(uid, PageRequest.of(page, size));

        // E5-03/RN-22: anexa o nome do hospital (Especificacao-API-v2.0 §3.5 — "visita + hospital"),
        // resolvendo os nomes em lote (um `findAllById` para a página, não 1:N).
        Map<String, String> nomesHospitais = resolverNomesHospitais(
                resultado.getContent().stream().map(VisitaDocument::getHospitalId).toList());
        List<VisitaResponse> content = resultado.getContent().stream()
                .map(v -> toResponse(v, nomesHospitais.get(v.getHospitalId())))
                .toList();
        return PageResponse.of(content, page, size, resultado.getTotalElements());
    }

    @Override
    public void processarExpiracoes() {
        Instant agora = Instant.now();

        // SUSPEITA em lote e atômico: a condição de tempo vai no próprio update, então um
        // heartbeat que chegue entre a leitura e a escrita não é desfeito (ARQ-04).
        mongoTemplate.updateMulti(
                new Query(Criteria.where(CAMPO_STATUS).is(StatusVisita.EM_ATENDIMENTO)
                        .and(CAMPO_ULTIMO_HEARTBEAT).lt(agora.minus(LIMITE_SUSPEITA))),
                new Update().set(CAMPO_STATUS, StatusVisita.SUSPEITA),
                VisitaDocument.class);

        List<VisitaDocument> expiradas = visitaRepository.findByStatusInAndUltimoHeartbeatBefore(
                STATUS_ATIVOS, agora.minus(LIMITE_EXPIRACAO));
        expiradas.forEach(v -> {
            Update update = new Update()
                    .set(CAMPO_STATUS, StatusVisita.EXPIRADA)
                    .set(CAMPO_SAIDA, v.getUltimoHeartbeat())
                    .set(CAMPO_DURACAO, (int) Duration.between(v.getEntrada(), v.getUltimoHeartbeat()).toMinutes());
            encerrarSeSemSinalNovo(v, apagarPontos(update));
        });
    }

    @Override
    public void processarGpsInterrompido() {
        Instant agora = Instant.now();

        // Pré-filtro seguro no Mongo, em vez de trazer TODA visita EM_ATENDIMENTO para a
        // JVM: `ultimoHeartbeat` é setado incondicionalmente no checkin/heartbeat (nunca
        // nulo para uma visita ativa) e nunca é anterior a `ultimaPosicaoEm` quando ambos
        // existem — confirmado lendo os dois pontos de escrita, não assumido — então
        // "ultimoHeartbeat < corte" é condição NECESSÁRIA (não suficiente) para
        // "ultimoSinalDe(v) < corte". O filtro fino abaixo continua idêntico ao anterior:
        // a decisão de negócio não muda, só o volume trazido do banco.
        Instant corte = agora.minus(LIMITE_GPS_INTERROMPIDO);
        List<VisitaDocument> semSinal = visitaRepository
                .findByStatusAndUltimoHeartbeatBefore(StatusVisita.EM_ATENDIMENTO, corte).stream()
                .filter(v -> Duration.between(ultimoSinalDe(v), agora).compareTo(LIMITE_GPS_INTERROMPIDO) > 0)
                .toList();
        if (!semSinal.isEmpty()) {
            log.info("[GpsInterrompido] {} visita(s) sem sinal há mais de {} min; encerrando como GPS_INTERROMPIDO",
                    semSinal.size(), LIMITE_GPS_INTERROMPIDO.toMinutes());
        }

        semSinal.forEach(v -> {
            // Preserva a duração parcial calculada a partir do último sinal (heartbeat ou posição),
            // e não do instante em que o job rodou (RN-06/E2-05).
            Instant ultimoSinal = ultimoSinalDe(v);
            Update update = new Update()
                    .set(CAMPO_STATUS, StatusVisita.GPS_INTERROMPIDO)
                    .set(CAMPO_SAIDA, ultimoSinal)
                    .set(CAMPO_DURACAO, (int) Duration.between(v.getEntrada(), ultimoSinal).toMinutes())
                    // `agora` (write time), não `ultimoSinal` (pode ser de até ~15min atrás, o
                    // ciclo deste job) — mesmo motivo do checkout, achado do code-review.
                    .set(CAMPO_PROCESSADO_EM, agora)
                    // Marca que a saída é a do último sinal, não a real: o checkout que ficou
                    // na fila do aparelho ainda pode corrigi-la (`corrigirSaidaDeVisitaSemSinal`).
                    .set(CAMPO_ENCERRADA_SEM_SINAL, true);
            encerrarSeSemSinalNovo(v, apagarPontos(update));
        });
    }

    @Override
    public long apagarPontosDeVisitasEncerradas() {
        // Rede de segurança do DAD-01: visitas encerradas antes desta regra, ou por um caminho
        // que não passe pelos encerramentos acima, perdem a trilha na próxima execução.
        Query query = new Query(Criteria.where(CAMPO_STATUS).nin(STATUS_ATIVOS).and(CAMPO_PONTOS_AMOSTRAIS).exists(true));
        return mongoTemplate.updateMulti(query, apagarPontos(new Update()), VisitaDocument.class).getModifiedCount();
    }

    @Override
    public long desvincularVisitasAntigas() {
        // DAD-01 B: depois do prazo, a visita perde quem a fez (conta e aparelho) e fica só
        // como dado agregado: hospital, entrada, saída, duração e status.
        Query query = new Query(Criteria.where("entrada").lt(Instant.now().minus(PRAZO_VINCULO_PESSOAL))
                .orOperator(Criteria.where(CAMPO_USUARIO).ne(null), Criteria.where(CAMPO_DISPOSITIVO).ne(null)));
        Update update = new Update().set(CAMPO_USUARIO, null).unset(CAMPO_DISPOSITIVO);
        return mongoTemplate.updateMulti(query, apagarPontos(update), VisitaDocument.class).getModifiedCount();
    }

    /**
     * A mesma regra do {@link VisitaDono}, como filtro do Mongo: visita logada do próprio
     * usuário, ou visita anônima do próprio aparelho.
     */
    private static Criteria criarCriterioDeDono(String usuarioId, String dispositivoId) {
        List<Criteria> donos = new java.util.ArrayList<>();
        if (usuarioId != null) {
            donos.add(Criteria.where(CAMPO_USUARIO).is(usuarioId));
        }
        if (dispositivoId != null && !dispositivoId.isBlank()) {
            donos.add(Criteria.where(CAMPO_USUARIO).is(null).and(CAMPO_DISPOSITIVO).is(dispositivoId));
        }
        if (donos.isEmpty()) {
            // Sem usuário nem aparelho ninguém é dono: filtro que não casa com nada.
            return Criteria.where(CAMPO_ID).exists(false);
        }
        return new Criteria().orOperator(donos);
    }

    /**
     * Encerra a visita só se ela continua ativa e sem sinal novo desde a leitura do job:
     * um heartbeat que chegue no meio muda {@code ultimoHeartbeat} e a visita segue aberta.
     */
    private void encerrarSeSemSinalNovo(VisitaDocument lida, Update update) {
        Criteria criteria = Criteria.where(CAMPO_ID).is(lida.getId())
                .and(CAMPO_STATUS).in(STATUS_ATIVOS)
                .and(CAMPO_ULTIMO_HEARTBEAT).is(lida.getUltimoHeartbeat());
        mongoTemplate.updateFirst(new Query(criteria), update, VisitaDocument.class);
    }

    /**
     * Aplica o update só se a visita ainda está ativa e devolve o documento já atualizado.
     * Se um job ou outro pedido a encerrou depois da leitura, responde 409, como uma visita
     * que já estava encerrada.
     */
    private VisitaDocument atualizarSeAtiva(String id, Update update) {
        Query query = new Query(Criteria.where(CAMPO_ID).is(id).and(CAMPO_STATUS).in(STATUS_ATIVOS));
        VisitaDocument salva = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), VisitaDocument.class);
        if (salva == null) {
            throw new ConflitoException("Visita já encerrada.");
        }
        return salva;
    }

    /**
     * DAD-01 A: os pontos de GPS só servem enquanto a visita está aberta. Ao encerrar ficam
     * entrada, saída e duração; a trilha de posições dentro da unidade de saúde (dado
     * sensível, art. 11 da LGPD) sai junto.
     */
    private static Update apagarPontos(Update update) {
        return update.unset(CAMPO_PONTOS_AMOSTRAIS);
    }

    /** Último sinal de vida da visita: o mais recente entre {@code ultimoHeartbeat} e {@code ultimaPosicaoEm} (RN-06/E2-05). */
    private Instant ultimoSinalDe(VisitaDocument v) {
        Instant heartbeat = v.getUltimoHeartbeat();
        Instant posicao = v.getUltimaPosicaoEm();
        if (heartbeat == null) {
            return posicao != null ? posicao : v.getEntrada();
        }
        if (posicao == null) {
            return heartbeat;
        }
        return heartbeat.isAfter(posicao) ? heartbeat : posicao;
    }

    // ------------------------------------------------------------------
    // Resolução de geofence / conflito (E2-01, E2-04)
    // ------------------------------------------------------------------

    /**
     * Valida que o ponto informado está dentro de ao menos um geofence ativo e resolve
     * o hospital correto em caso de sobreposição, escolhendo o de centroide mais próximo
     * do ponto (E2-04/RN-05). Quando o usuário já escolheu no empate
     * ({@code escolhidoNoDesempate}), vale a escolha, desde que o hospital contenha o ponto.
     */
    private ResolucaoGeofence resolverHospitalPorGeofence(CheckinRequest request) {
        PosicaoDto posicao = request.posicao();
        if (posicao == null) {
            throw new ValidacaoNegocioException("posicao é obrigatória para check-in via GEOFENCE.");
        }
        GeoJsonPoint ponto = new GeoJsonPoint(posicao.coordinates().getFirst(), posicao.coordinates().get(1));

        List<HospitalNoPonto> candidatos = hospitalConsulta.ativosComGeofenceContendo(ponto);

        if (candidatos.isEmpty()) {
            throw new ValidacaoNegocioException("A posição informada não está dentro do geofence de nenhum hospital.");
        }

        // Ordena por distância ao centroide (E2-04/RN-05); com um só candidato não há o que ordenar.
        List<HospitalNoPonto> ordenados = candidatos.stream()
                .sorted(Comparator.comparingDouble(h -> distanciaMetros(ponto, h.localizacao())))
                .toList();

        String escolhido;
        if (Boolean.TRUE.equals(request.escolhidoNoDesempate())) {
            if (ordenados.stream().noneMatch(h -> h.id().equals(request.hospitalId()))) {
                throw new ValidacaoNegocioException("A posição informada não está dentro do geofence do hospital escolhido.");
            }
            escolhido = request.hospitalId();
        } else {
            escolhido = ordenados.getFirst().id();
            // Empate (diferença ≤ 10m): não cria a visita; devolve candidatos para o app perguntar em 1 toque.
            if (ordenados.size() > 1 && isEmpate(ponto, ordenados.get(0), ordenados.get(1))) {
                throw new ConflitoGeofenceException(
                        "A posição está dentro de mais de um geofence com distâncias equivalentes. Escolha o hospital.",
                        ordenados.stream().map(h -> paraCandidato(ponto, h)).toList());
            }
        }

        return new ResolucaoGeofence(escolhido, ordenados.stream()
                .filter(h -> !h.id().equals(escolhido))
                .map(h -> paraCandidato(ponto, h))
                .toList());
    }

    private boolean isEmpate(GeoJsonPoint ponto, HospitalNoPonto maisProximo, HospitalNoPonto segundo) {
        double d1 = distanciaMetros(ponto, maisProximo.localizacao());
        double d2 = distanciaMetros(ponto, segundo.localizacao());
        return Math.abs(d1 - d2) <= LIMITE_EMPATE_METROS;
    }

    private CandidatoGeofence paraCandidato(GeoJsonPoint ponto, HospitalNoPonto hospital) {
        return CandidatoGeofence.builder()
                .hospitalId(hospital.id())
                .nome(hospital.nome())
                .distanciaMetros(distanciaMetros(ponto, hospital.localizacao()))
                .build();
    }

    /** A posição está dentro do geofence deste hospital? Sem posição, não (SEG-01). */
    private boolean isPosicaoNoHospital(String hospitalId, PosicaoDto posicao) {
        if (posicao == null) {
            return false;
        }
        double longitude = posicao.coordinates().getFirst();
        double latitude = posicao.coordinates().get(1);
        // Coordenada impossível faria o `$geoIntersects` falhar com 500; o check-in manual
        // continua aceito, só sem prova de presença.
        if (Math.abs(longitude) > 180 || Math.abs(latitude) > 90) {
            return false;
        }
        GeoJsonPoint ponto = new GeoJsonPoint(longitude, latitude);
        return hospitalConsulta.geofenceContem(hospitalId, ponto);
    }

    private String exigirHospitalAtivo(String hospitalId) {
        HospitalResumo hospital = hospitalConsulta.resumo(hospitalId)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Hospital não encontrado para o id informado."));
        if (!hospital.ativo()) {
            throw new ValidacaoNegocioException("Hospital inativo não pode receber check-in.");
        }
        return hospital.id();
    }

    /** Distância aproximada (haversine, em metros) entre dois pontos GeoJSON. */
    private double distanciaMetros(GeoJsonPoint a, GeoJsonPoint b) {
        final double raioTerraMetros = 6_371_000.0;
        double lat1 = Math.toRadians(a.getY());
        double lat2 = Math.toRadians(b.getY());
        double deltaLat = Math.toRadians(b.getY() - a.getY());
        double deltaLng = Math.toRadians(b.getX() - a.getX());

        double h = Math.sin(deltaLat / 2) * Math.sin(deltaLat / 2)
                + Math.cos(lat1) * Math.cos(lat2) * Math.sin(deltaLng / 2) * Math.sin(deltaLng / 2);
        return 2 * raioTerraMetros * Math.asin(Math.sqrt(h));
    }

    // ------------------------------------------------------------------
    // Autorização / consultas auxiliares
    // ------------------------------------------------------------------

    /**
     * Busca a visita e garante que está ativa e pertence a quem chama: o usuário autenticado,
     * quando a visita tem dono logado, ou o aparelho que fez o check-in, quando é anônima.
     */
    private VisitaDocument obterVisitaAtivaDoDono(String id, String usuarioId, String dispositivoId) {
        VisitaDocument visita = obterVisitaDoDono(id, usuarioId, dispositivoId);
        exigirVisitaAtiva(visita);
        return visita;
    }

    private VisitaDocument obterVisitaDoDono(String id, String usuarioId, String dispositivoId) {
        VisitaDocument visita = visitaRepository.findById(id)
                .orElseThrow(() -> new RecursoNaoEncontradoException("Visita não encontrada para o id informado."));

        if (!VisitaDono.isDonoDaVisita(visita, usuarioId, dispositivoId)) {
            // 403, não 401 (achado F-02 do pentest de 23/09/2026): quem chama pode até estar
            // autenticado; só não é dono desta visita (BOLA).
            throw new AcessoNegadoException("Visita não pertence ao usuário ou aparelho informado.");
        }
        return visita;
    }

    private static void exigirVisitaAtiva(VisitaDocument visita) {
        if (!STATUS_ATIVOS.contains(visita.getStatus())) {
            throw new ConflitoException("Visita já encerrada (status " + visita.getStatus() + ").");
        }
    }

    /**
     * Checkout que ficou na fila offline do aparelho e chegou depois de o job de GPS
     * interrompido encerrar a visita (teste de campo de 23/10/2026: sem internet na saída, a
     * visita ficou GPS_INTERROMPIDO com 0 min e o checkout com a hora real levou 409).
     *
     * <p>Só vale para a visita que o job encerrou ({@code encerradaSemSinal}), nunca para a
     * encerrada pelo aparelho ou pela pessoa, e só com a hora real da saída dentro da mesma
     * janela de 24h do {@code ocorridoEm} (RN-04). O aparelho que pediu
     * {@code gpsIndisponivel} confirma o GPS interrompido, e não há o que corrigir.</p>
     */
    private static boolean isCheckoutAtrasadoDeVisitaSemSinal(VisitaDocument visita, CheckoutRequest request, Instant agora) {
        return visita.getStatus() == StatusVisita.GPS_INTERROMPIDO
                && Boolean.TRUE.equals(visita.getEncerradaSemSinal())
                && !Boolean.TRUE.equals(request.gpsIndisponivel())
                && isMomentoOfflineAceito(request.ocorridoEm(), agora);
    }

    /**
     * Troca a saída do último sinal pela saída real e encerra como {@code FINALIZADA}. O update
     * é condicionado ao mesmo estado lido: duas cópias do checkout corrigem uma vez só, e a
     * segunda recebe 409, que o aparelho já trata como entregue.
     */
    private CheckoutResponse corrigirSaidaDeVisitaSemSinal(VisitaDocument visita, CheckoutRequest request, Instant agora) {
        Instant saida = resolverSaida(visita, request.ocorridoEm(), agora);
        Update update = new Update()
                .set(CAMPO_SAIDA, saida)
                .set(CAMPO_DURACAO, (int) Duration.between(visita.getEntrada(), saida).toMinutes())
                .set(CAMPO_STATUS, StatusVisita.FINALIZADA)
                // Write time: o indicador do hospital é recalculado com a duração nova.
                .set(CAMPO_PROCESSADO_EM, agora)
                .unset(CAMPO_ENCERRADA_SEM_SINAL);
        if (Boolean.TRUE.equals(request.encerramentoManual())) {
            update.set(CAMPO_ENCERRAMENTO_MANUAL, true);
        }
        Query query = new Query(Criteria.where(CAMPO_ID).is(visita.getId())
                .and(CAMPO_STATUS).is(StatusVisita.GPS_INTERROMPIDO)
                .and(CAMPO_ENCERRADA_SEM_SINAL).is(true));
        VisitaDocument salva = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), VisitaDocument.class);
        if (salva == null) {
            throw new ConflitoException("Visita já encerrada.");
        }
        log.info("[Visita] Checkout corrigiu visita encerrada sem sinal: atrasoSegundos={}, duracaoMinutos={}",
                Duration.between(saida, agora).toSeconds(), salva.getDuracaoMinutos());
        return CheckoutResponse.builder()
                .id(salva.getId())
                .saida(salva.getSaida())
                .duracaoMinutos(salva.getDuracaoMinutos())
                .status(salva.getStatus())
                .encerramentoManual(salva.isEncerramentoManual())
                .build();
    }

    /**
     * Saída do checkout: a hora do aparelho quando aceita ({@link #resolverMomento}), nunca antes
     * da entrada. Um {@code ocorridoEm} da fila offline com relógio errado produziria duração
     * negativa, que envenenaria a mediana de permanência (RN-15).
     */
    private static Instant resolverSaida(VisitaDocument visita, Instant ocorridoEm, Instant agora) {
        Instant saida = resolverMomento(ocorridoEm, agora);
        return saida.isBefore(visita.getEntrada()) ? visita.getEntrada() : saida;
    }

    /** O {@code ocorridoEm} que {@link #resolverMomento} aceita em vez do relógio do servidor. */
    private static boolean isMomentoOfflineAceito(Instant ocorridoEm, Instant agora) {
        return ocorridoEm != null
                && !ocorridoEm.isAfter(agora.plus(TOLERANCIA_RELOGIO))
                && !ocorridoEm.isBefore(agora.minus(LIMITE_EVENTO_OFFLINE));
    }

    private String exigirUsuario(String usuarioId) {
        if (usuarioId == null || usuarioId.isBlank()) {
            throw new NaoAutorizadoException("Usuário não autenticado.");
        }
        return usuarioId;
    }

    /**
     * Resolve o momento de um evento de visita.
     *
     * <p>O aplicativo informa {@code ocorridoEm} quando o evento foi detectado sem internet e
     * ficou na fila offline (OPS-05) — é o único jeito de a visita registrar a hora real da
     * entrada, e não a da reconexão. O campo vem de um endpoint público (OPS-03), então não é
     * confiável: só é aceito no passado recente, dentro da mesma janela de 24h em que uma
     * visita ainda faz sentido. Fora disso, ou ausente, vale o relógio do servidor.</p>
     *
     * <p>O limite não impede fraude — quem chama o endpoint já podia registrar uma visita
     * falsa esperando o tempo passar. Ele impede que um relógio errado no aparelho, que é o
     * caso comum, produza permanência de dias ou negativa nos indicadores (RN-15).</p>
     */
    private static Instant resolverMomento(Instant ocorridoEm, Instant agora) {
        if (!isMomentoOfflineAceito(ocorridoEm, agora)) {
            if (ocorridoEm != null) {
                // Relógio do aparelho muito errado ou fila parada há mais de 24h: vira aviso no
                // Sentry, porque a visita passa a contar da hora do servidor.
                log.warn("[Visita] ocorridoEm fora da janela aceita (atrasoSegundos={}); usando a hora do servidor",
                        Duration.between(ocorridoEm, agora).toSeconds());
            }
            return agora;
        }
        // Relógio levemente adiantado, dentro da tolerância: não deixa o evento no futuro.
        return ocorridoEm.isAfter(agora) ? agora : ocorridoEm;
    }

    private PontoAmostralDocument toPontoAmostral(PosicaoDto dto, Instant em) {
        return PontoAmostralDocument.builder()
                .posicao(new GeoJsonPoint(dto.coordinates().getFirst(), dto.coordinates().get(1)))
                .em(em)
                .build();
    }

    /** Resolve em lote (um único `findAllById`) o nome de exibição dos hospitais de uma página. */
    private Map<String, String> resolverNomesHospitais(List<String> ids) {
        List<String> distintos = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distintos.isEmpty()) {
            return Map.of();
        }
        return hospitalConsulta.resumos(distintos).stream()
                .collect(Collectors.toMap(HospitalResumo::id, HospitalResumo::nome, (a, b) -> a));
    }

    private VisitaResponse toResponse(VisitaDocument v) {
        return toResponse(v, null);
    }

    private VisitaResponse toResponse(VisitaDocument v, String hospitalNome) {
        // RN-07/E2-08: visita "curta" (< 2min) permanece no histórico, mas não é estatisticamente válida.
        boolean visitaValida = v.getDuracaoMinutos() == null || v.getDuracaoMinutos() >= 2;
        return VisitaResponse.builder()
                .id(v.getId())
                .usuarioId(v.getUsuarioId())
                .hospitalId(v.getHospitalId())
                .hospitalNome(hospitalNome)
                .entrada(v.getEntrada())
                .saida(v.getSaida())
                .duracaoMinutos(v.getDuracaoMinutos())
                .status(v.getStatus())
                .tipoPermanencia(v.getTipoPermanencia())
                .ultimoHeartbeat(v.getUltimoHeartbeat())
                .origem(v.getOrigem())
                .criadoEm(v.getCriadoEm())
                .visitaValida(visitaValida)
                .build();
    }
}
