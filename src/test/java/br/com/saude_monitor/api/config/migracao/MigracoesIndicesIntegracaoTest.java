package br.com.saude_monitor.api.config.migracao;

import br.com.saude_monitor.api.config.migracao.versoes.V001IndicesIniciais;
import br.com.saude_monitor.api.visita.seed.VisitaAtivaUnicaRunner;
import com.mongodb.client.MongoClient;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexResolver;
import org.springframework.data.mongodb.core.index.MongoPersistentEntityIndexResolver;
import org.springframework.data.mongodb.core.index.MongoPersistentEntityIndexResolver.IndexDefinitionHolder;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ARQ-07 na subida real da aplicação, com o auto-index desligado como em homologação e
 * produção: os índices só podem ter vindo das migrações.
 *
 * <p>O esperado não é uma lista escrita à mão: sai das anotações dos documentos, pelo mesmo
 * resolvedor que o auto-index do Spring Data usa. Assim, um {@code @Indexed} novo sem a
 * migração correspondente quebra este teste, e não a produção.</p>
 */
@Testcontainers
@SpringBootTest
@TestPropertySource(properties = {
        "spring.data.mongodb.auto-index-creation=false",
        "app.seed.enabled=false",
        "app.geofence.reconciliacao.enabled=false",
        "app.regiao-administrativa.reconciliacao.enabled=false"})
class MigracoesIndicesIntegracaoTest {

    @Container
    static final MongoDBContainer mongo = new MongoDBContainer("mongo:7.0");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    /** Índices que não vêm de anotação: o do {@code _id} e os parciais de visita ativa. */
    private static final Set<String> FORA_DAS_ANOTACOES = Set.of(
            "_id_", VisitaAtivaUnicaRunner.INDICE_USUARIO, VisitaAtivaUnicaRunner.INDICE_DISPOSITIVO);

    @Autowired
    private MongoTemplate mongoTemplate;

    @Autowired
    private MongoMappingContext mappingContext;

    @Autowired
    private MongoClient mongoClient;

    @Test
    @DisplayName("banco vazio sobe com exatamente os índices que as anotações declaram, e a v1 registrada")
    void bancoVazioRecebeOsIndicesDasAnotacoes() {
        assertThat(indicesNoBanco(mongoTemplate)).isEqualTo(indicesDasAnotacoes());
        assertThat(indicesDasAnotacoes()).hasSize(27);

        Document registro = mongoTemplate.getCollection(ExecutorMigracoes.COLECAO)
                .find(new Document("_id", 1)).first();
        assertThat(registro).isNotNull();
        assertThat(registro.getString("descricao")).isEqualTo(new V001IndicesIniciais().descricao());
    }

    @Test
    @DisplayName("banco que já tem os índices das anotações (dev e homologação hoje) aceita a v1 sem mudança")
    void v1NaoMudaBancoComIndicesDasAnotacoes() {
        // Outro banco no mesmo servidor, com os índices criados como o auto-index cria.
        MongoTemplate legado = new MongoTemplate(mongoClient, "legado-auto-index");
        for (IndexDefinitionHolder indice : definicoesDasAnotacoes()) {
            legado.indexOps(indice.getCollection()).createIndex(indice);
        }
        Map<String, String> antes = indicesNoBanco(legado);

        new V001IndicesIniciais().aplicar(legado);

        assertThat(indicesNoBanco(legado)).isEqualTo(antes).isEqualTo(indicesDasAnotacoes());
    }

    /** {@code coleção/nome} → chave e opções relevantes, do que as anotações declaram. */
    private Map<String, String> indicesDasAnotacoes() {
        Map<String, String> esperado = new TreeMap<>();
        for (IndexDefinitionHolder indice : definicoesDasAnotacoes()) {
            Document opcoes = indice.getIndexOptions();
            // Sem nome na anotação, o MongoDB nomeia pela chave (ex.: email_1_proposito_1).
            String nome = opcoes.containsKey("name") ? opcoes.getString("name") : nomePadrao(indice.getIndexKeys());
            esperado.put(indice.getCollection() + "/" + nome, descrever(indice.getIndexKeys(), opcoes));
        }
        return esperado;
    }

    private List<IndexDefinitionHolder> definicoesDasAnotacoes() {
        IndexResolver resolvedor = new MongoPersistentEntityIndexResolver(mappingContext);
        List<IndexDefinitionHolder> definicoes = new ArrayList<>();
        mappingContext.getPersistentEntities().stream()
                .filter(e -> e.isAnnotationPresent(org.springframework.data.mongodb.core.mapping.Document.class))
                .forEach(e -> resolvedor.resolveIndexFor(e.getTypeInformation())
                        .forEach(i -> definicoes.add((IndexDefinitionHolder) i)));
        return definicoes;
    }

    private static Map<String, String> indicesNoBanco(MongoTemplate template) {
        Map<String, String> noBanco = new TreeMap<>();
        for (String colecao : template.getCollectionNames()) {
            for (Document indice : template.getCollection(colecao).listIndexes()) {
                String nome = indice.getString("name");
                if (!FORA_DAS_ANOTACOES.contains(nome)) {
                    noBanco.put(colecao + "/" + nome, descrever((Document) indice.get("key"), indice));
                }
            }
        }
        return noBanco;
    }

    /** Chave na ordem (importa em índice composto) e as opções que mudam o comportamento. */
    private static String descrever(Document chave, Document opcoes) {
        List<String> campos = new ArrayList<>();
        chave.forEach((campo, tipo) -> campos.add(campo + ":" + normalizar(tipo)));
        return campos
                + " unique=" + opcoes.getBoolean("unique", false)
                + " sparse=" + opcoes.getBoolean("sparse", false)
                + " ttl=" + (opcoes.containsKey("expireAfterSeconds")
                        ? ((Number) opcoes.get("expireAfterSeconds")).longValue() : "-");
    }

    private static String nomePadrao(Document chave) {
        List<String> partes = new ArrayList<>();
        chave.forEach((campo, tipo) -> partes.add(campo + "_" + normalizar(tipo)));
        return String.join("_", partes);
    }

    /** 1 e 1L (ou 1.0) são a mesma direção; "2dsphere" fica como está. */
    private static String normalizar(Object tipo) {
        return tipo instanceof Number n ? String.valueOf(n.intValue()) : String.valueOf(tipo);
    }
}
