# Pulseira Verde — Backend

API REST em Spring Boot 4 com Java 25, responsavel por receber e persistir dados de autenticacao no MongoDB (Percona Server for MongoDB 7.0).

## Repositórios do projeto

| Repositório | Conteúdo |
|---|---|
| [pulseira-verde-mobile](https://github.com/devpointinnovations/pulseira-verde-mobile) | App Expo / React Native |
| [pulseira-verde-admin](https://github.com/devpointinnovations/pulseira-verde-admin) | Painel Admin Angular |
| **pulseira-verde-backend** (este) | API Spring Boot, deploy no Cloud Run (`deploy/google/`), testes de desempenho (`perf/`) |
| [pulseira-verde-docs](https://github.com/devpointinnovations/pulseira-verde-docs) | Documentação, ADRs, backlog, registros de homologação e site |

Até 29/10/2026 o backend era a pasta `backend/` do monorepo
[GabrielVogado/saude-monitor](https://github.com/GabrielVogado/saude-monitor). O histórico
foi preservado aqui; PRs antigos citados nas mensagens de commit (`#123`) são daquele
repositório. Referências a `backend/...` e `Documentos/...` em comentários antigos apontam,
agora, para a raiz deste repositório e para o pulseira-verde-docs.

---

## Pre-requisitos

| Ferramenta | Versao minima |
|---|---|
| Docker Desktop | 4.x |
| Docker Compose | v2 |

---

## Configuracao do ambiente

### 1. Variaveis de ambiente

Copie o arquivo de exemplo e ajuste as credenciais se necessario:

```powershell
cd D:\pulseira-verde-backend
Copy-Item .env.example .env
```

Variaveis disponiveis em `.env`:

| Variavel | Padrao |
|---|---|
| `MONGO_HOST` | `localhost` |
| `MONGO_PORT` | `27017` |
| `MONGO_DATABASE` | `saude_monitor` |
| `MONGO_AUTH_DB` | `admin` |
| `MONGO_USER` | `saude_monitor_user` |
| `MONGO_PASSWORD` | `saude_monitor_pass` |

---

## Subindo o ambiente com Docker (backend + banco)

### 2. Subir tudo com um comando

```powershell
cd D:\pulseira-verde-backend
docker compose --env-file .env up -d --build
```

Ver containers e status:

```powershell
docker compose ps
```

Ver logs do backend:

```powershell
docker compose logs -f backend
```

### 3. Validacao rapida da API

```powershell
$headers = @{"Content-Type"="application/json"}
$body    = '{"email":"usuario@teste.com","password":"senha123","rememberDevice":true}'
Invoke-WebRequest -Uri "http://localhost:8080/api/v1/auth/login" `
  -Method POST -Headers $headers -Body $body -UseBasicParsing |
  Select-Object -ExpandProperty Content
```

### 4. Opcional: executar backend local sem Docker

Se quiser rodar apenas o banco no Docker e o backend pela IDE/Gradle, voce precisa do Java 25 instalado:

```powershell
cd D:\pulseira-verde-backend
docker compose --env-file .env up -d percona-mongodb
Get-Content .env | ForEach-Object {
  if ($_ -match '^(?<k>[^#=]+)=(?<v>.*)$') {
    [System.Environment]::SetEnvironmentVariable($matches['k'], $matches['v'], 'Process')
  }
}
.\gradlew.bat bootRun
```

O Swagger UI e o `/v3/api-docs` ficam desligados sem perfil, em homologação e em produção
(SEG-07); só o perfil `dev` os liga. Para vê-los localmente sem carregar o perfil `dev`:

```powershell
.\gradlew.bat bootRun --args="--springdoc.api-docs.enabled=true --springdoc.swagger-ui.enabled=true"
```

---

## Endpoints

### POST `/api/v1/auth/login`

Autentica e-mail/senha (hash BCrypt contra `senhaHash` em `users`) e emite um par de
tokens JWT. Contrato completo em `Documentos/02-arquitetura-tecnica/Especificacao-API-v2.1.md` §3.1.

**Payload:**
```json
{
  "email": "usuario@teste.com",
  "password": "senha123"
}
```

**Resposta 200 OK:**
```json
{
  "accessToken": "eyJhbGciOi...",
  "refreshToken": "eyJhbGciOi...",
  "expiraEm": 900,
  "usuario": { "id": "...", "nome": "Marina Souza", "email": "usuario@teste.com", "papel": "USER" }
}
```

**Resposta 401** (`NAO_AUTORIZADO`): e-mail ou senha inválidos.

**Teste rapido:**
```powershell
$headers = @{"Content-Type"="application/json"}
$body    = '{"email":"usuario@teste.com","password":"senha123"}'
Invoke-WebRequest -Uri "http://localhost:8080/api/v1/auth/login" `
  -Method POST -Headers $headers -Body $body -UseBasicParsing |
  Select-Object -ExpandProperty Content
# Obs: Espera-se um erro 401 caso esse usuário não tenha sido previamente cadastrado
# (POST /api/v1/auth/registro) no banco
```

---

## Testes automatizados

```powershell
cd D:\pulseira-verde-backend
.\gradlew.bat test
```

`ArquiteturaModulosTest` (ArchUnit) impede ciclos entre módulos e acesso a `repository`/`document` de outro módulo. As violações já existentes ficam congeladas em `src/test/resources/archunit_store/` e só devem diminuir; violação nova deixa o teste vermelho.

---

## Parar o ambiente

```powershell
cd D:\pulseira-verde-backend
docker compose down
```

Para remover tambem o volume de dados:

```powershell
docker compose down -v
```

# Deploy
O deploy do backend e disparado por push em backend/ (workflow cd-backend-google.yml),
no Google Cloud Run. Ver deploy/google/README.md.
