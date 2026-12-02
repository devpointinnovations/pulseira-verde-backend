package br.com.saude_monitor.api.config.migracao;

import br.com.saude_monitor.api.config.trava.TravaDistribuida;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Aplica as {@link Migracao migrações} pendentes na subida da aplicação (ARQ-07).
 *
 * <p><b>Quando roda:</b> logo depois de todos os beans criados e antes de o servidor web
 * abrir a porta e de qualquer {@code ApplicationRunner} (seed, reconciliações). Assim
 * nenhuma requisição e nenhum seed encontra o banco sem os índices.</p>
 *
 * <p><b>Uma instância por vez:</b> a aplicação acontece sob a {@link TravaDistribuida}. Com
 * várias instâncias subindo juntas, uma aplica e as outras <i>esperam</i> (não pulam, como o
 * seed): só seguem quando não há mais nada pendente. Se a dona da trava morrer no meio, a
 * trava vence e quem estiver esperando assume.</p>
 *
 * <p><b>Falha derruba a subida:</b> uma migração que lança exceção, versões repetidas ou
 * espera esgotada interrompem o boot. Subir com o banco pela metade é pior: um índice único
 * que não existe deixa passar duplicata em silêncio.</p>
 *
 * <p>O que já foi aplicado fica em {@value #COLECAO}, um documento por versão
 * ({@code _id} = versão), com descrição, data e duração.</p>
 */
@Slf4j
@Component
public class ExecutorMigracoes implements SmartInitializingSingleton {

    /** Registro das migrações aplicadas. */
    public static final String COLECAO = "migracoes_aplicadas";

    /** Nome da trava das migrações ({@link TravaDistribuida}). */
    static final String NOME_TRAVA = "migracoes";

    /** Folga para aplicar tudo; se a dona morrer no meio, a trava vence e outra assume. */
    static final Duration VALIDADE_TRAVA = Duration.ofMinutes(5);

    /** Mais que a validade da trava: dá tempo de a trava de uma dona morta vencer. */
    static final Duration ESPERA_MAXIMA = VALIDADE_TRAVA.plusMinutes(1);

    static final Duration INTERVALO_ESPERA = Duration.ofSeconds(2);

    private final List<Migracao> migracoes;
    private final TravaDistribuida trava;
    private final MongoTemplate mongoTemplate;
    private final Duration esperaMaxima;
    private final Duration intervaloEspera;

    @Autowired
    public ExecutorMigracoes(List<Migracao> migracoes, TravaDistribuida trava, MongoTemplate mongoTemplate) {
        this(migracoes, trava, mongoTemplate, ESPERA_MAXIMA, INTERVALO_ESPERA);
    }

    ExecutorMigracoes(List<Migracao> migracoes, TravaDistribuida trava, MongoTemplate mongoTemplate,
                      Duration esperaMaxima, Duration intervaloEspera) {
        this.migracoes = ordenarEValidar(migracoes);
        this.trava = trava;
        this.mongoTemplate = mongoTemplate;
        this.esperaMaxima = esperaMaxima;
        this.intervaloEspera = intervaloEspera;
    }

    @Override
    public void afterSingletonsInstantiated() {
        executar();
    }

    /**
     * Aplica o que estiver pendente, esperando a vez se outra instância estiver aplicando.
     *
     * @throws IllegalStateException se uma migração falhar ou a espera se esgotar
     */
    public void executar() {
        Instant limite = Instant.now().plus(esperaMaxima);
        while (!pendentes().isEmpty()) {
            if (trava.executar(NOME_TRAVA, VALIDADE_TRAVA, this::aplicarPendentes)) {
                return;
            }
            if (Instant.now().isAfter(limite)) {
                throw new IllegalStateException("Migrações: outra instância segura a trava '" + NOME_TRAVA
                        + "' há mais de " + esperaMaxima.toSeconds() + " s e ainda há versões pendentes. "
                        + "Subida interrompida para não atender com o banco pela metade.");
            }
            log.info("[Migracoes] Outra instância está aplicando; aguardando {} ms.", intervaloEspera.toMillis());
            dormir();
        }
        log.info("[Migracoes] Banco em dia: {} migração(ões) conhecida(s), nenhuma pendente.", migracoes.size());
    }

    /** Roda com a trava: relê o registro, porque outra instância pode ter aplicado antes. */
    private void aplicarPendentes() {
        for (Migracao migracao : pendentes()) {
            log.info("[Migracoes] Aplicando v{}: {}", migracao.versao(), migracao.descricao());
            Instant inicio = Instant.now();
            try {
                migracao.aplicar(mongoTemplate);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Migração v" + migracao.versao() + " (" + migracao.descricao()
                        + ") falhou; subida interrompida. Nada dela foi registrado.", e);
            }
            long duracaoMs = Duration.between(inicio, Instant.now()).toMillis();
            mongoTemplate.getCollection(COLECAO).insertOne(new Document("_id", migracao.versao())
                    .append("descricao", migracao.descricao())
                    .append("aplicadaEm", Date.from(Instant.now()))
                    .append("duracaoMs", duracaoMs));
            log.info("[Migracoes] v{} aplicada em {} ms.", migracao.versao(), duracaoMs);
        }
    }

    private List<Migracao> pendentes() {
        Set<Integer> aplicadas = new HashSet<>();
        for (Document registro : mongoTemplate.getCollection(COLECAO).find()) {
            aplicadas.add(registro.getInteger("_id"));
        }
        return migracoes.stream().filter(m -> !aplicadas.contains(m.versao())).toList();
    }

    private void dormir() {
        try {
            Thread.sleep(intervaloEspera);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Migrações: espera interrompida.", e);
        }
    }

    private static List<Migracao> ordenarEValidar(List<Migracao> migracoes) {
        for (Migracao migracao : migracoes) {
            if (migracao.versao() <= 0) {
                throw new IllegalStateException("Migração " + migracao.getClass().getSimpleName()
                        + " com versão " + migracao.versao() + "; a versão precisa ser maior que zero.");
            }
        }
        var repetidas = migracoes.stream()
                .collect(Collectors.groupingBy(Migracao::versao,
                        Collectors.mapping(m -> m.getClass().getSimpleName(), Collectors.toList())))
                .entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .map(e -> "v" + e.getKey() + " " + e.getValue())
                .toList();
        if (!repetidas.isEmpty()) {
            throw new IllegalStateException("Migrações com a mesma versão: " + repetidas);
        }
        return migracoes.stream().sorted(Comparator.comparingInt(Migracao::versao)).toList();
    }
}
