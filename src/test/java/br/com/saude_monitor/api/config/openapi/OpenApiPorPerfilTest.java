package br.com.saude_monitor.api.config.openapi;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SEG-07: OpenAPI e Swagger UI ficam ligados só em dev. Sem perfil (padrão), hom e prod ficam desligados.
 * O caso prod em execução real é coberto por {@link OpenApiProducaoTest}.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"app.geofence.reconciliacao.enabled=false", "app.seed.enabled=false"})
class OpenApiPorPerfilTest {

    @Container
    static final MongoDBContainer mongo = new MongoDBContainer("mongo:7.0");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    @Autowired
    private MockMvc mockMvc;

    @Test
    void semPerfilContratoESwaggerNaoSaoServidos() throws Exception {
        mockMvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        mockMvc.perform(get("/swagger-ui.html")).andExpect(status().isNotFound());
    }

    @Test
    void perfilDevLigaOContratoEOSwagger() throws IOException {
        Properties propriedades = carregar("application-dev.properties");
        assertThat(propriedades.getProperty("springdoc.api-docs.enabled")).isEqualTo("true");
        assertThat(propriedades.getProperty("springdoc.swagger-ui.enabled")).isEqualTo("true");
    }

    @Test
    void perfilHomDesligaOContratoESwagger() throws IOException {
        Properties propriedades = carregar("application-hom.properties");
        assertThat(propriedades.getProperty("springdoc.api-docs.enabled")).isEqualTo("false");
        assertThat(propriedades.getProperty("springdoc.swagger-ui.enabled")).isEqualTo("false");
    }

    @Test
    void perfilProdDesligaContratoESwagger() throws IOException {
        Properties propriedades = carregar("application-prod.properties");
        assertThat(propriedades.getProperty("springdoc.api-docs.enabled")).isEqualTo("false");
        assertThat(propriedades.getProperty("springdoc.swagger-ui.enabled")).isEqualTo("false");
    }

    private static Properties carregar(String arquivo) throws IOException {
        Properties propriedades = new Properties();
        try (InputStream entrada = OpenApiPorPerfilTest.class.getClassLoader().getResourceAsStream(arquivo)) {
            assertThat(entrada).as("arquivo %s no classpath", arquivo).isNotNull();
            propriedades.load(entrada);
        }
        return propriedades;
    }
}
