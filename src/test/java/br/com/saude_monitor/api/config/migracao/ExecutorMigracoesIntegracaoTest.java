package br.com.saude_monitor.api.config.migracao;

import br.com.saude_monitor.api.config.trava.TravaDistribuida;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Executor de migrações contra Mongo real (ARQ-07): o registro e a exclusão entre instâncias
 * dependem do banco, então só um banco de verdade prova o comportamento.
 */
@Testcontainers
class ExecutorMigracoesIntegracaoTest {

    @Container
    static final MongoDBContainer mongo = new MongoDBContainer("mongo:7.0");

    private static MongoClient cliente;
    private static MongoTemplate mongoTemplate;

    private static final Duration ESPERA_CURTA = Duration.ofMillis(300);
    private static final Duration INTERVALO = Duration.ofMillis(50);

    /** Ordem em que as migrações de teste rodaram, entre todas as instâncias. */
    private final List<Integer> aplicadas = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void conectar() {
        cliente = MongoClients.create(mongo.getReplicaSetUrl());
        mongoTemplate = new MongoTemplate(cliente, "migracoes-teste");
    }

    @AfterAll
    static void desconectar() {
        cliente.close();
    }

    @BeforeEach
    void limpar() {
        mongoTemplate.dropCollection(ExecutorMigracoes.COLECAO);
        mongoTemplate.dropCollection(TravaDistribuida.COLECAO);
    }

    @Test
    @DisplayName("banco vazio recebe todas as migrações, em ordem de versão, e cada uma fica registrada")
    void bancoVazioRecebeTodasEmOrdem() {
        // Registradas fora de ordem de propósito: a ordem vem da versão, não da lista.
        executor(migracao(3), migracao(1), migracao(2)).executar();

        assertThat(aplicadas).containsExactly(1, 2, 3);
        List<Document> registros = mongoTemplate.getCollection(ExecutorMigracoes.COLECAO)
                .find().sort(new Document("_id", 1)).into(new ArrayList<>());
        assertThat(registros).extracting(r -> r.getInteger("_id")).containsExactly(1, 2, 3);
        assertThat(registros.getFirst().getString("descricao")).isEqualTo("migração de teste v1");
        assertThat(registros.getFirst().get("aplicadaEm")).isInstanceOf(Date.class);
        assertThat(registros.getFirst().get("duracaoMs")).isInstanceOf(Long.class);
    }

    @Test
    @DisplayName("segunda partida não reaplica o que já está registrado; só a versão nova roda")
    void segundaPartidaNaoReaplica() {
        executor(migracao(1), migracao(2)).executar();
        Document registroV1 = registro(1);

        executor(migracao(1), migracao(2)).executar();
        assertThat(aplicadas).containsExactly(1, 2);

        // Deploy seguinte trouxe a v3: só ela roda, e o registro da v1 não muda.
        executor(migracao(1), migracao(2), migracao(3)).executar();
        assertThat(aplicadas).containsExactly(1, 2, 3);
        assertThat(registro(1)).isEqualTo(registroV1);
    }

    @Test
    @DisplayName("duas instâncias subindo juntas aplicam cada migração uma vez só, e as duas sobem")
    void duasInstanciasAplicamUmaVezSo() throws Exception {
        CountDownLatch largada = new CountDownLatch(1);
        CountDownLatch dentroDaMigracao = new CountDownLatch(1);
        CountDownLatch soltar = new CountDownLatch(1);
        // A v1 segura a trava até o teste soltar, para a outra instância com certeza
        // encontrar a trava ocupada e ter de esperar.
        Migracao lenta = migracao(1, _ -> {
            dentroDaMigracao.countDown();
            aguardar(soltar);
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> subidas = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                // Cada instância tem a sua trava (dono próprio), como em dois contêineres.
                ExecutorMigracoes instancia = new ExecutorMigracoes(List.of(lenta, migracao(2)),
                        new TravaDistribuida(mongoTemplate), mongoTemplate, Duration.ofSeconds(30), INTERVALO);
                subidas.add(pool.submit(() -> {
                    aguardar(largada);
                    instancia.executar();
                }));
            }
            largada.countDown();
            assertThat(dentroDaMigracao.await(10, TimeUnit.SECONDS)).isTrue();
            // A outra instância está esperando, e não seguiu sem as migrações.
            await().during(INTERVALO.multipliedBy(4)).atMost(Duration.ofSeconds(5))
                    .until(() -> subidas.stream().noneMatch(Future::isDone));
            soltar.countDown();

            for (Future<?> subida : subidas) {
                subida.get(10, TimeUnit.SECONDS); // nenhuma das duas falhou
            }
            assertThat(aplicadas).containsExactly(1, 2);
            assertThat(mongoTemplate.getCollection(ExecutorMigracoes.COLECAO).countDocuments()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("migração que falha interrompe a subida, não é registrada e roda de novo na próxima")
    void falhaInterrompeENaoRegistra() {
        Migracao quebrada = migracao(2, _ -> {
            throw new IllegalArgumentException("índice em conflito");
        });

        assertThatThrownBy(() -> executor(migracao(1), quebrada, migracao(3)).executar())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("v2")
                .hasRootCauseMessage("índice em conflito");

        // A v1 ficou; a v2 não, e a v3 nem começou.
        assertThat(aplicadas).containsExactly(1);
        assertThat(mongoTemplate.getCollection(ExecutorMigracoes.COLECAO).countDocuments()).isEqualTo(1);
        // A trava foi liberada: a próxima subida, já corrigida, aplica a v2 e a v3.
        executor(migracao(1), migracao(2), migracao(3)).executar();
        assertThat(aplicadas).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("espera esgotada com outra instância segurando a trava interrompe a subida")
    void esperaEsgotadaInterrompe() {
        ocuparTrava();

        assertThatThrownBy(() -> executor(migracao(1)).executar())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("trava");
        assertThat(aplicadas).isEmpty();
    }

    @Test
    @DisplayName("trava de uma instância que morreu vence e quem espera assume")
    void travaVencidaEAssumida() {
        mongoTemplate.getCollection(TravaDistribuida.COLECAO).insertOne(new Document("_id", ExecutorMigracoes.NOME_TRAVA)
                .append("dono", "instancia-morta")
                .append("expiraEm", Date.from(Instant.now().plusMillis(150))));

        new ExecutorMigracoes(List.of(migracao(1)), new TravaDistribuida(mongoTemplate), mongoTemplate,
                Duration.ofSeconds(5), INTERVALO).executar();

        assertThat(aplicadas).containsExactly(1);
    }

    @Test
    @DisplayName("sem nada pendente, não toca na trava")
    void semPendentesNaoPegaTrava() {
        executor(migracao(1)).executar();
        ocuparTrava();

        executor(migracao(1)).executar(); // não espera nem falha: nada a fazer

        assertThat(aplicadas).containsExactly(1);
    }

    @Test
    @DisplayName("espera interrompida interrompe a subida e preserva o sinal de interrupção")
    void esperaInterrompida() throws Exception {
        ocuparTrava();
        ExecutorMigracoes instancia = new ExecutorMigracoes(List.of(migracao(1)), new TravaDistribuida(mongoTemplate),
                mongoTemplate, Duration.ofSeconds(30), Duration.ofSeconds(10));
        AtomicReference<Throwable> erro = new AtomicReference<>();
        AtomicBoolean interrompidaAoFim = new AtomicBoolean();
        Thread subida = Thread.ofPlatform().start(() -> {
            try {
                instancia.executar();
            } catch (RuntimeException e) {
                erro.set(e);
            }
            interrompidaAoFim.set(Thread.currentThread().isInterrupted());
        });
        // Espera a instância entrar na espera de 10 s, e a interrompe ali.
        await().atMost(Duration.ofSeconds(10)).until(() -> subida.getState() == Thread.State.TIMED_WAITING);
        subida.interrupt();
        subida.join(10_000);

        assertThat(erro.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("interrompida");
        assertThat(interrompidaAoFim).isTrue();
        assertThat(aplicadas).isEmpty();
    }

    @Test
    @DisplayName("versões repetidas ou não positivas impedem a subida")
    void versoesInvalidas() {
        assertThatThrownBy(() -> executor(migracao(1), migracao(2), migracao(2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mesma versão")
                .hasMessageContaining("v2");
        assertThatThrownBy(() -> executor(migracao(0)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("maior que zero");
    }

    @Test
    @DisplayName("a aplicação acontece na subida do contexto, antes dos runners")
    void rodaAoFimDaCriacaoDosBeans() {
        executor(migracao(1)).afterSingletonsInstantiated();

        assertThat(aplicadas).containsExactly(1);
    }

    private ExecutorMigracoes executor(Migracao... migracoes) {
        return new ExecutorMigracoes(List.of(migracoes), new TravaDistribuida(mongoTemplate), mongoTemplate,
                ESPERA_CURTA, INTERVALO);
    }

    private Migracao migracao(int versao) {
        return migracao(versao, _ -> { });
    }

    private Migracao migracao(int versao, Consumer<MongoTemplate> efeito) {
        return new Migracao() {
            @Override
            public int versao() {
                return versao;
            }

            @Override
            public String descricao() {
                return "migração de teste v" + versao;
            }

            @Override
            public void aplicar(MongoTemplate template) {
                efeito.accept(template);
                aplicadas.add(versao);
            }
        };
    }

    private Document registro(int versao) {
        return mongoTemplate.getCollection(ExecutorMigracoes.COLECAO).find(new Document("_id", versao)).first();
    }

    /** Outra instância, viva, com a trava das migrações. */
    private void ocuparTrava() {
        mongoTemplate.getCollection(TravaDistribuida.COLECAO).insertOne(new Document("_id", ExecutorMigracoes.NOME_TRAVA)
                .append("dono", "outra-instancia")
                .append("expiraEm", Date.from(Instant.now().plus(Duration.ofMinutes(5)))));
    }

    private static void aguardar(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
