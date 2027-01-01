# ContextFlow

A multi-tenant document question-answering app. Upload PDF, DOCX or text files, ask a question, and get a streamed answer with the passages it was based on.

It is a portfolio project: four Spring Boot services and a Python worker, joined by Kafka, with search in PostgreSQL. It runs locally with Docker Compose. It is not deployed anywhere, and it is not production-ready. [What does not work yet](#what-does-not-work-yet) says why.

## How it works

```
Browser ──► API gateway :8090 ──┬─► auth-service        accounts, tokens
            checks the token,   ├─► ingestion-service ──► S3, PostgreSQL, Kafka
            limits the rate     └─► query-service ──────► PostgreSQL, Redis, model
                                                             ▲
            Kafka ──► embedding-worker (Python) ── chunks and vectors
```

**Upload.** The ingestion service checks the file type, stores the file in S3, saves the document as `PENDING`, publishes an event to Kafka, and returns a job id. The worker extracts the text, splits it, embeds it with `all-MiniLM-L6-v2`, writes the chunks to PostgreSQL, and marks the document `COMPLETED`.

**Question.** The query service embeds the question with the same model and finds the five closest chunks belonging to the caller's tenant. It sends those sources first, then streams the model's answer.

## Run it

You need Docker.

```bash
./scripts/dev-env.sh                          # creates .env with a private signing secret
docker compose --profile full up -d --build   # the first build downloads PyTorch and the embedding model
```

Open http://localhost:3001, register an organisation, upload a file, and ask about it.

**By default no language model is called.** The answer is a fixed mock text and the page says so, but the sources are really retrieved. To get real answers for free, install [Ollama](https://ollama.com), run `ollama pull gemma3`, and put this in `.env`:

```bash
LLM_MODE=openai
OPENAI_BASE_URL=http://host.docker.internal:11434/v1
OPENAI_MODEL=gemma3
OPENAI_API_KEY=ollama
```

OpenAI itself works too: set `LLM_MODE=openai` and `OPENAI_API_KEY`, and leave out the base URL.

<details>
<summary>The same thing with curl</summary>

```bash
BASE=http://localhost:8090/api/v1

TOKEN=$(curl -s $BASE/auth/register -H "Content-Type: application/json" \
  -d '{"organizationName":"Acme","slug":"acme","adminEmail":"admin@acme.com","adminPassword":"password123"}' \
  | jq -r .accessToken)

JOB=$(curl -s $BASE/documents/upload -H "Authorization: Bearer $TOKEN" \
  -F "file=@notes.txt;type=text/plain" | jq -r .jobId)

curl -s $BASE/documents/jobs/$JOB/status -H "Authorization: Bearer $TOKEN" | jq .status

curl -N $BASE/query -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"question":"What are these notes about?"}'
```
</details>

Traces are in Jaeger at http://localhost:16686 and metrics in Prometheus at http://localhost:9090.

## Test it

```bash
mvn test                                      # needs Docker: starts its own PostgreSQL and Redis

cd embedding-worker
pip install -r requirements-dev.txt
ruff check . && pytest tests                  # needs Docker: starts its own Kafka and PostgreSQL

cd ../frontend && npm ci && npm run build
```

## Decisions

**Tenant isolation comes from the token.** The gateway and the three Java services behind it each check the token's signature, and take the tenant id from it, never from a request field or header. Both sides of the search join filter on it. The gateway and the auth service also check whether a token was logged out. Ingestion and query do not, so Compose does not publish their ports. The embedding worker checks no token at all: it only turns text into vectors, and its port is open to this machine only.

**An email belongs to one account.** Login asks only for email and password, so two accounts with one email would be ambiguous. This once let anyone break someone else's login by registering their address. A unique index now prevents it. The cost: registering tells you whether an address is taken, and addresses are not verified.

**A refresh token works once.** A single conditional `UPDATE` picks the winner when several requests use the same token at the same moment. Refresh and logout lock the user's row, so a logout cannot miss a token that is just being issued. Logging out ends the current session at once. The user's other sessions can no longer refresh, but their access tokens last until they expire, at most 15 minutes.

**The answer cache remembers a model call, not a question.** The key covers the tenant, the model and its settings, the ids of the retrieved chunks, and the exact prompt. Search runs every time, so when documents change what is retrieved, the old answer is no longer found. It saves the model call, not the search.

**A stream always ends with `done` or `error`.** One class writes to the client. A separate timer ends answers that take too long, because Spring's own timeout arrives after the stream can no longer be written to. The time limit includes waiting for a free worker.

**PostgreSQL holds the vectors.** Chunks sit next to the documents they came from, so one query can filter by tenant and join to the filename, with no second database to run.

**Search compares every chunk of one tenant, without a vector index.** The first version used an HNSW index, which finds the nearest chunks across all tenants and filters afterwards. In a test with 35,500 synthetic chunks, a tenant with 5,000 of them got no results, because another tenant's chunks were closer to the question. Exact search returned all five, in about 1.5 ms for that tenant and 7 ms for one with 30,000 chunks. The time grows with the tenant's size, so a very large tenant would need an index of its own.

**A crashed worker continues where it stopped.** It used to tell Kafka that a whole batch was done after the first document, so a crash lost the rest. Each document is now confirmed on its own, after its chunks are saved. If the worker stops between the two, it gets the document again, sees the chunks and only marks it `COMPLETED`. [A test](embedding-worker/tests/test_crash.py) kills the worker with `kill -9` at these points, with a real Kafka and PostgreSQL. Documents that got stuck before this fix stay stuck.

## What does not work yet

**Documents can still get stuck:**

- A failed document is marked `FAILED` and is not retried once a later one succeeds.
- If Kafka is down during an upload, the event can be lost and the document stays `PENDING`.

- If an error stops the worker's Kafka consumer, uploads are not processed until the worker is restarted. Its health check then fails, but nothing restarts it.

**Also missing or limited:**

- The web page does not renew its access token, so users have to sign in again after 15 minutes.
- Documents cannot be deleted or replaced.
- Search quality has not been measured. Search uses vectors only, with no keyword search or reranking.
- The embedding model reads at most 256 tokens, and dense 1,000-character chunks can exceed that. The rest is not searchable.
- If the user leaves mid-answer, the model provider still finishes generating it.
- A suspended user keeps access until their token expires, at most 15 minutes.
- Scanned PDFs need OCR, which is not included.
- The Grafana dashboard has panels for metrics that are not collected, including latency percentiles and Kafka lag.
- Spring Boot 3.3 and Spring Cloud 2023.0 no longer receive free updates, and `kafka-python-ng` is archived.
- There is no cloud deployment. Earlier Helm charts and an AWS deploy job had never been run, so they were removed.

## Layout

```
api-gateway/         Spring Cloud Gateway: token check, rate limits, CORS
auth-service/        organisations, users, login, refresh, logout
ingestion-service/   uploads, document status, database migrations for documents and chunks
query-service/       search, prompt, model call, streaming, answer cache
embedding-worker/    Python: text extraction, chunking, embeddings
frontend/            React
observability/       Prometheus and Grafana configuration
```

Built with the help of AI coding agents.
