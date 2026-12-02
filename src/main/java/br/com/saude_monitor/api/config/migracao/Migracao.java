package br.com.saude_monitor.api.config.migracao;

import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Uma mudança versionada no banco (ARQ-07): índices hoje, e qualquer ajuste de estrutura
 * que precise acontecer uma vez só, na ordem, em todo ambiente.
 *
 * <p>Cada migração é um bean do Spring. O {@link ExecutorMigracoes} aplica, em ordem
 * crescente de {@link #versao()}, as que ainda não estão em
 * {@value ExecutorMigracoes#COLECAO}, e registra cada uma ao terminar.</p>
 *
 * <p><b>Regras para quem escreve uma migração:</b></p>
 * <ul>
 *   <li>Migração aplicada não se edita: o banco de homologação e o de produção já a têm
 *       registrada e não a rodam de novo. Para mudar algo, escreva a próxima versão.</li>
 *   <li>Use o nome da coleção e dos campos por extenso, e não a classe do documento: a
 *       migração descreve o banco naquela versão, mesmo que o documento mude depois.</li>
 *   <li>Seja idempotente. Se a instância morrer depois de aplicar e antes de registrar, a
 *       próxima subida aplica de novo ({@code createIndex} com a mesma definição não faz
 *       nada).</li>
 * </ul>
 */
public interface Migracao {

    /** Número da versão, maior que zero e único. Define a ordem de aplicação. */
    int versao();

    /** O que a migração faz, em uma linha. Fica gravado no registro. */
    String descricao();

    /**
     * Aplica a migração. Qualquer exceção interrompe o executor e a subida da aplicação, e
     * a versão não é registrada.
     */
    void aplicar(MongoTemplate mongoTemplate);
}
