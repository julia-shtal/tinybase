# Conventions (shared by all portfolio projects)

These rules apply to every project unless its PLAN.md overrides them.

## Working rules for Claude Code
- Read `PLAN.md` and this file fully before writing code.
- Implement milestones **in order**. Do not start the next milestone until the current one meets its acceptance criteria.
- After each milestone: run the full test suite and linters, update `README.md`, tick the milestone's checkboxes in `PLAN.md`, commit locally on the milestone branch.
- **Git:** one local branch per milestone (`milestone/m<N>-<name>`). Never push, merge, rebase, pull or open PRs; the user does all remote and merge operations (see `CLAUDE.md`).
- Small, focused commits using Conventional Commits (`feat:`, `fix:`, `test:`, `docs:`, `refactor:`, `chore:`, `ci:`).
- No `Co-Authored-By: Claude …` trailer or other AI attribution lines in commit messages.
- When something is ambiguous, pick the simplest option consistent with PLAN.md and record it in `docs/DECISIONS.md` (date, decision, reason, alternatives).
- Never commit secrets. Use `.env.example` with placeholder values; real values come from environment variables.
- Do not add a dependency without a reason. Prefer the standard library and well-maintained, widely used packages. Pin versions in lockfiles.
- No dead code, no commented-out code, no TODOs without an issue reference in `docs/DECISIONS.md`.
- Use only data, assets and fonts whose licence allows public use. Record each source and licence in `docs/ATTRIBUTION.md`.

## Language toolchains
**Java**
- Java 21 (use records, sealed interfaces, pattern matching, virtual threads where useful).
- Maven with the wrapper (`./mvnw`). Multi-module when the PLAN says so.
- Spring Boot 3.x (latest stable) for web services.
- Tests: JUnit 5 + AssertJ; Testcontainers for Postgres/Redis/etc.; JMH for benchmarks when requested.
- Format: Spotless with google-java-format. Static analysis: Error Prone or SpotBugs (choose one, keep the build green).
- Coverage: JaCoCo; core/domain modules ≥ 80 % line coverage.
- Persistence: Flyway migrations, never `ddl-auto=update`.
- Security: Spring Security for any authenticated endpoint; validate all input (Jakarta Validation); OWASP dependency-check in CI (fail on CVSS ≥ 7).

**Python**
- Python 3.12, managed with `uv` (`pyproject.toml` + `uv.lock`).
- Lint/format: `ruff` (lint + format). Types: `mypy` in strict mode for library code.
- Tests: `pytest` (+ `pytest-cov`, core ≥ 80 %). Web: FastAPI + Pydantic v2.
- ML: PyTorch; log experiments to a simple CSV/JSON plus plots under `reports/` (no paid tracking services). Fix random seeds.

**TypeScript / front end**
- Node 22 LTS, `pnpm`, Vite, TypeScript `strict: true`.
- Lint/format: ESLint (typescript-eslint) + Prettier.
- Unit tests: Vitest. End-to-end smoke tests: Playwright (at least one test that loads the app and exercises the main flow).
- Accessibility: keyboard-usable controls, visible focus, `prefers-reduced-motion` respected, colour contrast AA.
- Performance budget: first load JS ≤ 300 KB gzipped unless the PLAN says otherwise.

## Repository layout (baseline)
```
README.md            # see "README requirements"
PLAN.md              # the plan (keep checkboxes updated)
CLAUDE.md            # instructions for Claude Code
CONVENTIONS.md       # this file
docs/DECISIONS.md    # architecture decision log
docs/ATTRIBUTION.md  # data/asset sources and licences
docs/architecture.md # diagrams (Mermaid) and component descriptions
.github/workflows/ci.yml
docker-compose.yml   # only if there is more than one service
LICENSE              # MIT
```

## CI (GitHub Actions)
- On every push and PR: install, lint, type-check, unit tests, build.
- Integration/e2e tests in a separate job (may use services/Testcontainers).
- Static front ends: deploy to GitHub Pages (or Cloudflare Pages when custom headers are needed) when the user pushes to `main`.
- Back ends: build a Docker image and push to GHCR on tags `v*` (the user creates and pushes tags).
- Cache dependencies (Maven, uv, pnpm).

## README requirements
1. One-sentence pitch + animated GIF or short video of the app (record with the app's own demo mode where possible).
2. Live demo link (if deployable) and "Run locally in 3 commands".
3. Architecture diagram (Mermaid) and a short "How it works" with the key algorithm explained.
4. "Design decisions & trade-offs" (link to `docs/DECISIONS.md`).
5. Benchmarks / evaluation results when the PLAN asks for them, with how to reproduce.
6. Tech stack badges are optional; keep the README scannable.

## Definition of done (per milestone)
- Acceptance criteria in PLAN.md met and demonstrated by tests where feasible.
- `lint`, `typecheck`, `test` all green locally and in CI.
- README and docs reflect the new behaviour.
- No new warnings in the build.
