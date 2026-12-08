package br.com.saude_monitor.api.config.monitoramento;

import io.sentry.Sentry;
import io.sentry.SentryOptions;
import io.sentry.spring.boot4.SentryAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** Com SENTRY_DSN o starter liga e usa o filtro da LGPD; sem ele, o Sentry fica desligado. */
class SentryConfiguracaoTest {

    private final ApplicationContextRunner contexto = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SentryAutoConfiguration.class))
            .withBean(FiltroSentryLgpd.class)
            .withPropertyValues("sentry.send-default-pii=false", "sentry.max-request-body-size=none");

    @AfterEach
    void fechar() {
        Sentry.close();
    }

    @Test
    void comDsnLigaOSentryComOFiltroDaLgpdESemDadoPessoal() {
        contexto.withPropertyValues("sentry.dsn=https://chave@o0.ingest.sentry.io/0", "sentry.environment=hom")
                .run(ctx -> {
                    SentryOptions opcoes = ctx.getBean(SentryOptions.class);
                    FiltroSentryLgpd filtro = ctx.getBean(FiltroSentryLgpd.class);
                    assertThat(opcoes.getBeforeSend()).isSameAs(filtro);
                    assertThat(opcoes.getBeforeBreadcrumb()).isSameAs(filtro);
                    assertThat(opcoes.isSendDefaultPii()).isFalse();
                    assertThat(opcoes.getEnvironment()).isEqualTo("hom");
                });
    }

    @Test
    void semDsnOSentryNaoSobe() {
        contexto.run(ctx -> assertThat(ctx).doesNotHaveBean(SentryOptions.class));
    }
}
