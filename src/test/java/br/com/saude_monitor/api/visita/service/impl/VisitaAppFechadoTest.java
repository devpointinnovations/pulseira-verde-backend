package br.com.saude_monitor.api.visita.service.impl;

import br.com.saude_monitor.api.hospital.document.HospitalDocument;
import br.com.saude_monitor.api.hospital.repository.HospitalRepository;
import br.com.saude_monitor.api.hospital.service.HospitalConsulta;
import br.com.saude_monitor.api.visita.document.OrigemVisita;
import br.com.saude_monitor.api.visita.document.StatusVisita;
import br.com.saude_monitor.api.visita.document.VisitaDocument;
import br.com.saude_monitor.api.visita.dto.CheckinRequest;
import br.com.saude_monitor.api.visita.dto.CheckinResponse;
import br.com.saude_monitor.api.visita.dto.CheckoutRequest;
import br.com.saude_monitor.api.visita.dto.CheckoutResponse;
import br.com.saude_monitor.api.visita.dto.PosicaoDto;
import br.com.saude_monitor.api.visita.repository.VisitaRepository;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.geo.GeoJsonPoint;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Horários da visita com o app fechado (teste de campo de 07/12/2026, RN-01 e RN-03): o app
 * confirma a entrada depois dos 2 min e a saída depois dos 5 min, às vezes só quando é aberto,
 * e manda a hora real em {@code ocorridoEm}. O servidor tem de gravar essa hora, e não a do
 * recebimento, e deixar no log o atraso de cada confirmação, sem dado pessoal.
 */
class VisitaAppFechadoTest {

    private static final PosicaoDto POSICAO = new PosicaoDto("Point", List.of(-48.0742, -15.9023));
    private static final String APARELHO = "anon-app-fechado";

    private final Map<String, VisitaDocument> banco = new HashMap<>();
    private VisitaServiceImpl visitaService;
    private VisitaRepository visitaRepository;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setup() {
        visitaRepository = mock(VisitaRepository.class);
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);
        visitaService = new VisitaServiceImpl(visitaRepository,
                new HospitalConsulta(mock(HospitalRepository.class), mongoTemplate), mongoTemplate);

        HospitalDocument hospital = HospitalDocument.builder().id("h1").nome("UBS 1").ativo(true)
                .localizacao(new GeoJsonPoint(-48.0742, -15.9023)).build();
        when(mongoTemplate.find(any(Query.class), eq(HospitalDocument.class))).thenReturn(List.of(hospital));
        when(visitaRepository.findFirstByDispositivoIdAndStatusInOrderByEntradaDesc(anyString(), any()))
                .thenAnswer(inv -> banco.values().stream()
                        .filter(v -> StatusVisita.ATIVOS.contains(v.getStatus())).findFirst());
        when(visitaRepository.save(any(VisitaDocument.class))).thenAnswer(inv -> {
            VisitaDocument v = inv.getArgument(0);
            v.setId("v1");
            banco.put(v.getId(), v);
            return v;
        });
        when(visitaRepository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(banco.get(inv.<String>getArgument(0))));
        when(visitaRepository.findByStatusAndUltimoHeartbeatBefore(eq(StatusVisita.EM_ATENDIMENTO), any(Instant.class)))
                .thenAnswer(inv -> banco.values().stream()
                        .filter(v -> v.getStatus() == StatusVisita.EM_ATENDIMENTO
                                && v.getUltimoHeartbeat().isBefore(inv.getArgument(1)))
                        .toList());
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(VisitaDocument.class))).thenAnswer(inv -> aplicarNoBanco(inv.getArgument(0), inv.getArgument(1)));
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(VisitaDocument.class)))
                .thenAnswer(inv -> {
                    aplicarNoBanco(inv.getArgument(0), inv.getArgument(1));
                    return null;
                });

        logs = new ListAppender<>();
        logs.start();
        loggerDoServico().addAppender(logs);
    }

    @AfterEach
    void soltarLogs() {
        loggerDoServico().detachAppender(logs);
    }

    private static Logger loggerDoServico() {
        Logger logger = (Logger) LoggerFactory.getLogger(VisitaServiceImpl.class);
        logger.setLevel(Level.INFO);
        return logger;
    }

    private VisitaDocument aplicarNoBanco(Query query, Update update) {
        VisitaDocument v = banco.get(String.valueOf(query.getQueryObject().get("_id")));
        return v == null ? null : VisitaServiceImplTest.aplicar(v, update);
    }

    private CheckinResponse entrarComAppFechado(Instant entradaReal) {
        return visitaService.checkin(CheckinRequest.builder()
                .hospitalId(null)
                .origem(OrigemVisita.GEOFENCE)
                .posicao(POSICAO)
                .dispositivoId(APARELHO)
                .ocorridoEm(entradaReal)
                .build(), null);
    }

    private CheckoutResponse sairComAppFechado(String id, Instant saidaReal) {
        return visitaService.checkout(id, CheckoutRequest.builder()
                .posicao(null)
                .gpsIndisponivel(null)
                .encerramentoManual(null)
                .ocorridoEm(saidaReal)
                .dispositivoId(APARELHO)
                .build(), null);
    }

    private List<String> mensagens(Level nivel) {
        return logs.list.stream().filter(e -> e.getLevel() == nivel).map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void entradaConfirmadaSoNaAberturaDoAppComecaNaHoraRealDaEntrada() {
        Instant entradaReal = Instant.now().minus(Duration.ofMinutes(40));

        CheckinResponse resposta = entrarComAppFechado(entradaReal);

        assertEquals(entradaReal, resposta.entrada());
        assertTrue(resposta.criado());
        assertTrue(banco.get("v1").getPresencaComprovada(), "40 min ainda está dentro dos 45 min da presença comprovada");
    }

    @Test
    void cicloCompletoComAppFechadoRegistraEntradaESaidaReais() {
        Instant entradaReal = Instant.now().minus(Duration.ofMinutes(55));
        Instant saidaReal = entradaReal.plus(Duration.ofMinutes(50));

        CheckinResponse checkin = entrarComAppFechado(entradaReal);
        CheckoutResponse checkout = sairComAppFechado(checkin.id(), saidaReal);

        assertEquals(entradaReal, checkin.entrada());
        assertEquals(saidaReal, checkout.saida());
        assertEquals(50, checkout.duracaoMinutos());
        assertEquals(StatusVisita.FINALIZADA, checkout.status());
    }

    @Test
    void visitaSemSinalEncerradaPeloJobEhCorrigidaPeloCheckoutComAHoraReal() {
        Instant entradaReal = Instant.now().minus(Duration.ofHours(2));
        CheckinResponse checkin = entrarComAppFechado(entradaReal);
        // Sem o acompanhamento em primeiro plano não há heartbeat: o último sinal é o do check-in.
        banco.get(checkin.id()).setUltimoHeartbeat(entradaReal.plus(Duration.ofMinutes(2)));

        visitaService.processarGpsInterrompido();
        assertEquals(StatusVisita.GPS_INTERROMPIDO, banco.get(checkin.id()).getStatus());

        Instant saidaReal = entradaReal.plus(Duration.ofMinutes(90));
        CheckoutResponse checkout = sairComAppFechado(checkin.id(), saidaReal);

        assertEquals(StatusVisita.FINALIZADA, checkout.status());
        assertEquals(saidaReal, checkout.saida());
        assertEquals(90, checkout.duracaoMinutos());
        assertTrue(mensagens(Level.INFO).stream().anyMatch(m -> m.startsWith("[GpsInterrompido] 1 visita(s)")));
        assertTrue(mensagens(Level.INFO).stream().anyMatch(m -> m.startsWith("[Visita] Checkout corrigiu visita encerrada sem sinal")
                && m.contains("duracaoMinutos=90")));
    }

    @Test
    void checkinECheckoutDeixamNoLogOAtrasoDaConfirmacaoSemDadoPessoal() {
        Instant entradaReal = Instant.now().minus(Duration.ofMinutes(40));
        CheckinResponse checkin = entrarComAppFechado(entradaReal);
        sairComAppFechado(checkin.id(), Instant.now().minus(Duration.ofMinutes(10)));

        List<String> info = mensagens(Level.INFO);
        assertTrue(info.stream().anyMatch(m -> m.startsWith("[Visita] Check-in criado")
                && m.contains("origem=GEOFENCE") && m.contains("horaDoAparelho=true") && m.contains("atrasoSegundos=2400")),
                () -> "log do check-in não encontrado: " + info);
        assertTrue(info.stream().anyMatch(m -> m.startsWith("[Visita] Checkout")
                && m.contains("horaDoAparelho=true") && m.contains("atrasoSegundos=600") && m.contains("duracaoMinutos=30")),
                () -> "log do checkout não encontrado: " + info);
        logs.list.forEach(e -> {
            String m = e.getFormattedMessage();
            assertFalse(m.contains(APARELHO), "o log não leva o identificador do aparelho: " + m);
            assertFalse(m.contains("15.9023") || m.contains("48.0742"), "o log não leva coordenada: " + m);
        });
    }

    @Test
    void ocorridoEmForaDaJanelaViraAvisoEUsaAHoraDoServidor() {
        Instant antigo = Instant.now().minus(Duration.ofDays(3));

        CheckinResponse resposta = entrarComAppFechado(antigo);

        assertTrue(resposta.entrada().isAfter(antigo));
        List<String> avisos = mensagens(Level.WARN);
        assertEquals(1, avisos.size(), () -> "esperava um aviso: " + avisos);
        assertTrue(avisos.getFirst().contains("fora da janela") && avisos.getFirst().contains("atrasoSegundos=259200"),
                avisos.getFirst());
    }

    @Test
    void checkinSemOcorridoEmNaoGeraAviso() {
        CheckinResponse resposta = entrarComAppFechado(null);

        assertTrue(resposta.criado());
        assertTrue(mensagens(Level.WARN).isEmpty());
        assertTrue(mensagens(Level.INFO).stream().anyMatch(m -> m.contains("horaDoAparelho=false")));
    }
}
