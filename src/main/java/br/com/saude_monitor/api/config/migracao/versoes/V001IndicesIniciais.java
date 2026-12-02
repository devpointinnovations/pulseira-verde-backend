package br.com.saude_monitor.api.config.migracao.versoes;

import br.com.saude_monitor.api.config.migracao.Migracao;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.GeoSpatialIndexType;
import org.springframework.data.mongodb.core.index.GeospatialIndex;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexDefinition;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * v1 (ARQ-07): os índices que até aqui nasciam das anotações dos documentos
 * ({@code @Indexed}, {@code @CompoundIndex}, {@code @GeoSpatialIndexed}), com os mesmos
 * nomes e opções que o auto-index do Spring Data dava a eles.
 *
 * <p>Num banco que já os tem (desenvolvimento, homologação), {@code createIndex} com a
 * mesma definição não faz nada, e a versão só é registrada. Se algum existir com outra
 * definição, o MongoDB recusa e a subida para, em vez de seguir com um índice diferente do
 * que o código espera.</p>
 *
 * <p>Ficam de fora os dois índices únicos parciais de visita ativa, que o
 * {@code VisitaAtivaUnicaRunner} cria depois de encerrar duplicadas.</p>
 */
@Component
public class V001IndicesIniciais implements Migracao {

    @Override
    public int versao() {
        return 1;
    }

    @Override
    public String descricao() {
        return "Índices que vinham das anotações dos documentos";
    }

    @Override
    public void aplicar(MongoTemplate mongoTemplate) {
        criar(mongoTemplate, "agregados_hospitais",
                asc("hospitalId").unique());

        criar(mongoTemplate, "codigos_verificacao",
                new Index().on("email", Sort.Direction.ASC).on("proposito", Sort.Direction.ASC)
                        .named("email_1_proposito_1").unique(),
                ttl("expiraEm"));

        criar(mongoTemplate, "feedbacks",
                composto("idx_hospital_criado", "hospitalId", "criadoEm"),
                asc("visitaId").unique(),
                asc("criadoEm"),
                asc("editadoEm").sparse());

        criar(mongoTemplate, "hospitais",
                new Index().on("ativo", Sort.Direction.ASC).on("tipo", Sort.Direction.ASC).named("idx_ativo_tipo"),
                asc("cnpj").unique().sparse(),
                asc("codigoCnes").unique().sparse(),
                asc("importKey").unique().sparse(),
                new GeospatialIndex("geofence").typed(GeoSpatialIndexType.GEO_2DSPHERE).named("geofence_2dsphere"),
                new GeospatialIndex("localizacao").typed(GeoSpatialIndexType.GEO_2DSPHERE).named("localizacao_2dsphere"),
                asc("regiaoAdministrativa"));

        criar(mongoTemplate, "refresh_tokens_revogados",
                ttl("expiraEm"));

        criar(mongoTemplate, "sugestoes_hospitais",
                asc("status"));

        criar(mongoTemplate, "users",
                asc("email").unique());

        criar(mongoTemplate, "visitas",
                composto("idx_hospital_entrada", "hospitalId", "entrada"),
                composto("idx_usuario_entrada", "usuarioId", "entrada"),
                composto("idx_status_saida", "status", "saida"),
                composto("idx_status_heartbeat", "status", "ultimoHeartbeat"),
                composto("idx_status_processado", "status", "processadoEm"),
                asc("entrada"),
                asc("status"),
                asc("ultimoHeartbeat"),
                asc("ultimaPosicaoEm"),
                asc("processadoEm"));
    }

    private static void criar(MongoTemplate mongoTemplate, String colecao, IndexDefinition... indices) {
        IndexOperations operacoes = mongoTemplate.indexOps(colecao);
        for (IndexDefinition indice : indices) {
            operacoes.createIndex(indice);
        }
    }

    /** Índice simples ascendente com o nome do campo, como o {@code @Indexed} sem nome. */
    private static Index asc(String campo) {
        return new Index().on(campo, Sort.Direction.ASC).named(campo);
    }

    /** TTL que expira no instante gravado no campo ({@code @Indexed(expireAfter = "0s")}). */
    private static Index ttl(String campo) {
        return asc(campo).expire(Duration.ZERO);
    }

    /** {@code { primeiro: 1, segundo: -1 }}: o padrão "por dono, mais recente primeiro". */
    private static Index composto(String nome, String primeiro, String segundo) {
        return new Index().on(primeiro, Sort.Direction.ASC).on(segundo, Sort.Direction.DESC).named(nome);
    }
}
