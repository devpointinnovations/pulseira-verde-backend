package br.com.saude_monitor.api.integracao;

import br.com.saude_monitor.api.config.security.JwtService;
import br.com.saude_monitor.api.config.security.UsuarioAutenticavel;
import br.com.saude_monitor.api.feedback.document.FeedbackDocument;
import br.com.saude_monitor.api.feedback.repository.FeedbackRepository;
import br.com.saude_monitor.api.user.document.Papel;
import br.com.saude_monitor.api.user.document.UserDocument;
import br.com.saude_monitor.api.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contagem de feedbacks da visão geral do painel (F-11), com o filtro de segurança real e
 * Mongo real: só ADMIN lê, e só feedbacks dos últimos 90 dias entram no total.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class AdminFeedbackContagemIntegracaoTest extends IntegracaoTestBase {

    @Container
    static final MongoDBContainer mongo = new MongoDBContainer("mongo:7.0");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    private static final String URL = "/api/v1/admin/feedbacks/contagem";

    @Autowired
    private FeedbackRepository feedbackRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        feedbackRepository.deleteAll();
        Instant agora = Instant.now();
        salvarFeedback(agora.minus(Duration.ofDays(1)));
        salvarFeedback(agora.minus(Duration.ofDays(89)));
        // Fora da janela: não pode entrar no total.
        salvarFeedback(agora.minus(Duration.ofDays(91)));
    }

    private void salvarFeedback(Instant criadoEm) {
        feedbackRepository.save(FeedbackDocument.builder()
                .visitaId(UUID.randomUUID().toString())
                .hospitalId("hospital-contagem")
                .nota(4)
                .comentario("comentário que não pode vazar")
                .criadoEm(criadoEm)
                .build());
    }

    private String token(Papel papel, String email) {
        UserDocument usuario = userRepository.save(UserDocument.builder()
                .fullName("Usuário de teste")
                .email(email)
                .senhaHash(passwordEncoder.encode("Senha!123"))
                .papel(papel)
                .active(true)
                .build());
        return jwtService.generateAccessToken(UsuarioAutenticavel.builder().email(usuario.getEmail()).build());
    }

    @Test
    void semTokenRetorna401() throws Exception {
        mockMvc.perform(get(URL)).andExpect(status().isUnauthorized());
    }

    @Test
    void usuarioComumRetorna403() throws Exception {
        String tokenUser = token(Papel.USER, "usuario-contagem-fb@saude-teste.com");
        mockMvc.perform(get(URL).header("Authorization", "Bearer " + tokenUser))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminVeSoOTotalDosUltimosNoventaDias() throws Exception {
        String tokenAdmin = token(Papel.ADMIN, "admin-contagem-fb@saude-teste.com");
        mockMvc.perform(get(URL).header("Authorization", "Bearer " + tokenAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.dias").value(90))
                .andExpect(jsonPath("$.desde").exists())
                .andExpect(jsonPath("$.ate").exists())
                // Só o agregado: nada de feedback individual (RN-19).
                .andExpect(jsonPath("$", not(hasKey("content"))))
                .andExpect(jsonPath("$", not(hasKey("comentario"))));
    }
}
