package br.com.saude_monitor.api.config.monitoramento;

import io.sentry.Breadcrumb;
import io.sentry.Hint;
import io.sentry.SentryEvent;
import io.sentry.protocol.Message;
import io.sentry.protocol.Request;
import io.sentry.protocol.SentryException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** O que sai para o Sentry não leva e-mail, token, coordenada nem parâmetros da URL (LGPD). */
class FiltroSentryLgpdTest {

    private static final String JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1MSJ9.c2lnbmF0dXJh";

    private final FiltroSentryLgpd filtro = new FiltroSentryLgpd();

    @Test
    void limparTrocaEmailTokenECoordenadaEMantemORestoDoTexto() {
        assertEquals("Falha para [email] com Bearer [token] em [coordenada],[coordenada] (status 503)",
                FiltroSentryLgpd.limpar("Falha para maria.silva+1@gmail.com com Bearer " + JWT
                        + " em -15.902345,-48.074210 (status 503)"));
    }

    @Test
    void limparMantemNumerosCurtosENulo() {
        assertEquals("atrasoSegundos=2400, duracaoMinutos=50, versao 1.0.0", FiltroSentryLgpd.limpar(
                "atrasoSegundos=2400, duracaoMinutos=50, versao 1.0.0"));
        assertNull(FiltroSentryLgpd.limpar(null));
    }

    @Test
    void eventoPerdeQueryStringCookiesECorpoELimpaMensagemEExcecao() {
        Request request = new Request();
        request.setUrl("https://api/api/v1/hospitais/proximos?lat=-15.9023&lon=-48.0742");
        request.setQueryString("lat=-15.9023&lon=-48.0742");
        request.setCookies("SESSION=abc");
        request.setData(Map.of("email", "maria@gmail.com"));
        Message message = new Message();
        message.setMessage("Usuário {} não encontrado");
        message.setFormatted("Usuário maria@gmail.com não encontrado");
        message.setParams(List.of("maria@gmail.com"));
        SentryException excecao = new SentryException();
        excecao.setValue("token " + JWT + " inválido");
        SentryEvent evento = new SentryEvent();
        evento.setRequest(request);
        evento.setMessage(message);
        evento.setExceptions(List.of(excecao));

        SentryEvent limpo = filtro.execute(evento, new Hint());

        assertSame(evento, limpo);
        assertEquals("https://api/api/v1/hospitais/proximos", request.getUrl());
        assertNull(request.getQueryString());
        assertNull(request.getCookies());
        assertNull(request.getData());
        assertEquals("Usuário [email] não encontrado", message.getFormatted());
        assertEquals("Usuário {} não encontrado", message.getMessage());
        assertEquals(List.of("[email]"), message.getParams());
        assertEquals("token [token] inválido", excecao.getValue());
    }

    @Test
    void eventoSemRequestNemMensagemPassaSemErro() {
        SentryEvent evento = new SentryEvent();

        assertSame(evento, filtro.execute(evento, new Hint()));
    }

    @Test
    void requestSemUrlEMensagemSemParametrosPassamSemErro() {
        Request request = new Request();
        Message message = new Message();
        message.setFormatted("Erro não tratado");
        SentryEvent evento = new SentryEvent();
        evento.setRequest(request);
        evento.setMessage(message);

        filtro.execute(evento, new Hint());

        assertNull(request.getUrl());
        assertNull(message.getParams());
        assertEquals("Erro não tratado", message.getFormatted());
    }

    @Test
    void urlSemQueryFicaComoEsta() {
        Breadcrumb trilha = new Breadcrumb();
        trilha.setData("url", "https://api/api/v1/visitas/checkin");

        filtro.execute(trilha, new Hint());

        assertEquals("https://api/api/v1/visitas/checkin", trilha.getData("url"));
    }

    @Test
    void trilhaPerdeQueryDaUrlEDadoPessoalDaMensagem() {
        Breadcrumb trilha = new Breadcrumb();
        trilha.setMessage("Reenvio para joao@empresa.com.br");
        trilha.setData("url", "https://api.resend.com/emails?to=joao@empresa.com.br");

        Breadcrumb limpa = filtro.execute(trilha, new Hint());

        assertSame(trilha, limpa);
        assertEquals("Reenvio para [email]", trilha.getMessage());
        assertEquals("https://api.resend.com/emails", trilha.getData("url"));
    }

    @Test
    void trilhaSemUrlNemMensagemPassaSemErro() {
        Breadcrumb trilha = new Breadcrumb();

        assertSame(trilha, filtro.execute(trilha, new Hint()));
    }
}
