package br.com.saude_monitor.api.config.monitoramento;

import io.sentry.Breadcrumb;
import io.sentry.Hint;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.protocol.Message;
import io.sentry.protocol.Request;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Última barreira antes de um evento ou trilha sair para o Sentry (LGPD): tira e-mail, token
 * JWT e coordenada do texto, e da requisição tira a query string (onde vão lat/lon), os cookies
 * e o corpo. O {@code sentry.send-default-pii=false} já deixa de fora cabeçalhos de autenticação,
 * IP e usuário; este filtro cobre o que vem dentro de mensagens de log e de exceção.
 *
 * <p>O starter do Sentry registra sozinho os beans destes dois tipos; sem {@code SENTRY_DSN}
 * nada é enviado e o filtro não roda.</p>
 */
@Component
public class FiltroSentryLgpd implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeBreadcrumbCallback {

    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]++@[\\w-]++\\.[\\w.-]++");
    private static final Pattern JWT = Pattern.compile("eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+");
    /** Grau decimal com 4 casas ou mais (~11 m): é assim que lat/lon aparecem em mensagens. */
    private static final Pattern COORDENADA = Pattern.compile("-?\\b\\d{1,3}\\.\\d{4,}\\b");

    static String limpar(String texto) {
        if (texto == null) {
            return null;
        }
        String semToken = JWT.matcher(texto).replaceAll("[token]");
        String semEmail = EMAIL.matcher(semToken).replaceAll("[email]");
        return COORDENADA.matcher(semEmail).replaceAll("[coordenada]");
    }

    private static String semQuery(String url) {
        if (url == null) {
            return null;
        }
        int inicio = url.indexOf('?');
        return inicio < 0 ? url : url.substring(0, inicio);
    }

    @Override
    public SentryEvent execute(SentryEvent event, Hint hint) {
        Request request = event.getRequest();
        if (request != null) {
            request.setUrl(semQuery(request.getUrl()));
            request.setQueryString(null);
            request.setCookies(null);
            request.setData(null);
        }
        Message message = event.getMessage();
        if (message != null) {
            message.setMessage(limpar(message.getMessage()));
            message.setFormatted(limpar(message.getFormatted()));
            if (message.getParams() != null) {
                message.setParams(message.getParams().stream().map(FiltroSentryLgpd::limpar).toList());
            }
        }
        if (event.getExceptions() != null) {
            event.getExceptions().forEach(e -> e.setValue(limpar(e.getValue())));
        }
        return event;
    }

    @Override
    public Breadcrumb execute(Breadcrumb breadcrumb, Hint hint) {
        breadcrumb.setMessage(limpar(breadcrumb.getMessage()));
        if (breadcrumb.getData("url") instanceof String url) {
            breadcrumb.setData("url", semQuery(url));
        }
        return breadcrumb;
    }
}
