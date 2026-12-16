# Ejecución de pagos entre cuentas (BIAN Payment Execution)

> Como Debtor de una cuenta corriente
> Quiero ejecutar una transferencia hacia un Creditor
> Para que el pago se liquide una sola vez y quede trazado con ISO 20022

The developer reads Spanish: write explanations and code comments in Spanish; keep the names the specification uses.

## Goal

Make the scenarios of `features/payment_execution.feature` pass in this java/quarkus project. The feature file is the contract: reviewers and `ghk converge` measure the code against it, so behaviour it does not describe is out of scope, and a scenario that only passes with a placeholder does not count.

## Scenarios

1. Ejecución de un pago aceptado
2. Solicitud duplicada con la misma llave de idempotencia
3. Solicitud sin un token de acceso válido
4. Pago rechazado por fondos insuficientes

## Done when

- `ghk verify --strict` passes: every scenario runs (the generated step definitions start pending, and pending or skipped scenarios fail the strict run).
- `ghk converge -f features/payment_execution.feature` reports the feature CONVERGED.
- `ghk validate` reports no contract drift: the HTTP routes, payloads and events stay those of the generated contract, which clients and other services already use.
If one of them fails, its output names the scenario, file or route; fix that and run it again.

## What is already there

- The contract: `contracts/payment-execution/` (OpenAPI, AsyncAPI) and the merged `openapi.json` / `asyncapi.json`.
- The runtime kernel: command dispatch, validation of the field rules, roles, idempotency, outbox, reads. It already passes its own tests; build on it rather than around it.
- `ghk graph --scope features/payment_execution.feature` lists the generated files and tests that belong to this feature; `ghk lint --explain-ir -f features/payment_execution.feature` shows where each generated name comes from.
- The generated code shows the conventions of this stack in this project (naming, layout, error handling, test style): new code that matches it is easier to review than code in another idiom.

## Stack and architecture

- java/quarkus: persistence jdbc on postgresql, validation jakarta-validation, auth jwt-bcrypt, messaging pubsub, tests junit.
- Hexagonal Architecture (Ports & Adapters): Isolated domain core connected to external frameworks via inbound and outbound ports and adapters.
- The domain code does not import `express`, `@nestjs/common`, `prisma`, `typeorm`, `axios`: it stays testable without the framework or the database, and `ghk validate` checks the layer boundaries.

## Rules that apply

- Queries are parameterized and secrets come from the environment (`.env.example` lists them): SQL built from strings and committed secrets are what the security gates reject first.
- The organization's constitution (`.ghk/constitution.yaml`), checked by `ghk validate`:
  - required: CQRS for complex domain logic
  - required: Ports and Adapters (Hexagonal) for external dependencies
  - not allowed: Direct database queries from Controllers
  - not allowed: Global state mutations
  - not allowed: Circular dependencies between modules
  - data classification RESTRICTED; auth provider JWT bearer tokens (HS256); the tenant comes only from the token claim; secrets: Never hardcode secrets: read them from environment variables, provided by the platform secret manager in production..
- Paths that need human approval are listed by `ghk firewall policy -f features/payment_execution.feature`; leave those for the developer.

## Industry standards

Standards: BIAN Service Landscape 12.0; ISO 20022 Financial Services Messaging.
Canonical model: BIAN Service Domains (control records, service operations) + ISO 20022 Business Model.

Rules of this industry (its reviewers and the industry lint rules check them):
- Map each feature to exactly one BIAN Service Domain (@bian:<ServiceDomain>); an internal API exposes operations of that single domain only.
- Use BIAN service operations for commands (Initiate, Update, Execute, Request, Retrieve, Control, Exchange, Notify) and the domain control record as the aggregate.
- Model payment data with ISO 20022 terms and types: Debtor/Creditor, amounts as decimal + ISO 4217 currency, never floating point.
- Monetary commands require an Idempotency-Key and must emit their events through the transactional outbox.
- Separate Inner APIs (single service domain, canonical model) from Outer APIs (channel orchestration).
- Never persist or log full card numbers (PAN), CVV or credentials; mask account identifiers in logs.

Vocabulary: Debtor (not "payer"/"sender"/"ordenante"); Creditor (not "payee"/"receiver"/"beneficiario"); Customer Agreement (not "contract"/"contrato").

Compliance reminders (engineering guidance, not certification): PCI DSS (card data); SOX (financial reporting controls); PSD2 / Open Banking (strong customer authentication); AML / KYC.
Full rules, glossary and sources: @.ghk/state/industry-context.md

## Deployment readiness

The service ships as one image (port 8080, probes /q/health/live / /q/health/ready) configured only by environment variables: `DATABASE_URL`, `JWT_SECRET`, `GHK_BROKER`, `PUBSUB_PROJECT_ID`, `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_SERVICE_NAME`.
The deployment pipeline, its probes and rolling updates rely on these:
- Read configuration only from environment variables (the list above); never hardcode hosts, URLs, credentials, tokens or keys, and never commit .env files.
- A new setting is a new environment variable: add it to .env.example and to the deployment code (Terraform variables / Helm values), which a human approves.
- Keep the probes working: liveness /q/health/live must not depend on external systems; readiness /q/health/ready answers 200 only when the service can serve traffic.
- Publish domain events only through the transactional outbox (runtime CommandService); never call the broker from domain or HTTP code. The broker is chosen at start-up (GHK_BROKER).
- Log to stdout/stderr (structured, no secrets or personal data) and keep no state on the container filesystem: instances are replaced at any time.
- Handle SIGTERM: stop taking work, finish in-flight requests, then exit (rolling deployments and scale-in send it).
- Database changes must be backward compatible with the previous release (expand, then contract): both versions run side by side during a deployment.
- Do not change Dockerfile, .dockerignore or deploy/** without human approval (agent firewall); the image must stay multi-stage and non-root.

Full context and checklist: .ghk/state/deployment-context.md

## Planning the work

Plan the order yourself. One feature usually fits in one agent: its domain, adapters and tests share most of their context. Hand work to sub-agents when parts need different context or can run at the same time, such as several features or services, or a long exploration whose details the main task does not need.
