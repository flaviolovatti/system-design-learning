# Caderno de System Design

Este é um de cinco cadernos de estudo. A [Trilha dos cadernos](https://flaviolovatti.github.io/) diz por onde começar e onde um continua o outro.

Padrões de system design implementados em Java puro, sem dependências. Cada exemplo tem:

- uma **demo executável** (`XxxDemo.java`) que roda cenários e imprime o que acontece passo a passo;
- uma **página em `docs/`** com o fluxo em diagramas, simulador, trade-offs e perguntas de entrevista.

Abra [`docs/index.html`](docs/index.html) no navegador para ver o caderno completo.

## Onde cada tema mora

Este caderno é um de cinco, e cada um tem o seu recorte:

- [**design-pattern-learning**](https://github.com/flaviolovatti/design-pattern-learning): padrões dentro de um processo, isto é, como organizar classes e objetos (GoF, padrões de aplicação do Fowler, princípios, idiomas, concorrência local, cliente de API e UI).
- [**software-architecture-learning**](https://github.com/flaviolovatti/software-architecture-learning): decisões e estrutura de um sistema e dos times (estilos, DDD, migração, testes e registros de decisão).
- [**system-design-learning**](https://github.com/flaviolovatti/system-design-learning): o que acontece entre várias máquinas e em escala (dados, consistência, tráfego e estudos de caso).
- [**api-design-learning**](https://github.com/flaviolovatti/api-design-learning): o contrato de uma API visto de fora (recursos, formatos, semântica HTTP, gRPC e GraphQL, erros e evolução).
- [**security-learning**](https://github.com/flaviolovatti/security-learning): o que pode dar errado de propósito (identidade e tokens, identidade de workload, chaves e segredos, ameaças e cadeia de suprimentos).

Quando um tema aparece em mais de um caderno, ele tem uma casa, onde recebe o tratamento completo. Nos outros fica uma seção curta, com link para a casa.

## Como rodar

Requer JDK 21 ou mais recente. Não é preciso instalar o Maven: o wrapper (`./mvnw`) baixa a versão certa na primeira execução.

```bash
./mvnw -q compile exec:java                       # lista os exemplos
./mvnw -q compile exec:java -Dexec.args=11        # roda pelo número
./mvnw -q compile exec:java -Dexec.args=raft      # ou pelo id
```

Ou gere o jar uma vez e rode direto:

```bash
./mvnw -q package
java -jar target/system-design-learning-1.0-SNAPSHOT.jar saga
```

Na IDE, abra a pasta como projeto Maven e rode o `main` de qualquer `XxxDemo`.

## Conferindo as páginas

As páginas são HTML estático, e os trechos de código e as saídas que elas mostram são cópias. Um script confere que elas continuam em dia com o código e entre si (Launcher, navegação de cada grupo, índice, README e links):

```bash
python3 scripts/check_docs.py          # conferências estáticas
python3 scripts/check_docs.py --siblings   # também os links para os outros quatro cadernos, clonados ao lado
scripts/run_all.sh                     # roda todas as demos e falha se alguma der erro
scripts/run_all.sh 2 4                 # só a parte 2 de 4, como no CI
```

O GitHub Actions roda as duas conferências a cada push (`.github/workflows/check.yml`), com as demos divididas em quatro jobs paralelos.

## Exemplos

| #  | Exemplo                       | Código                                                | Diagrama |
|----|-------------------------------|-------------------------------------------------------|----------|
| 01 | Rate limiter: token bucket    | `ratelimiting/tokenbucket`                            | [docs](docs/ratelimiting/01-rate-limiter-token-bucket.html) |
| 02 | Rate limiter: sliding window  | `ratelimiting/slidingwindow`                          | [docs](docs/ratelimiting/02-rate-limiter-sliding-window.html) |
| 03 | Rate limiter: leaky bucket    | `ratelimiting/leakybucket`                            | [docs](docs/ratelimiting/03-rate-limiter-leaky-bucket.html) |
| 04 | Consistent hashing            | `partitioning/consistenthashing`                      | [docs](docs/partitioning/04-consistent-hashing.html) |
| 05 | Load balancer                 | `traffic/loadbalancer`                                | [docs](docs/traffic/05-load-balancer.html) |
| 06 | Circuit breaker               | `resilience/circuitbreaker`                           | [docs](docs/resilience/06-circuit-breaker.html) |
| 07 | Bulkhead                      | `resilience/bulkhead`                                 | [docs](docs/resilience/07-bulkhead.html) |
| 08 | Retry com backoff             | `resilience/retry`                                    | [docs](docs/resilience/08-retry-backoff.html) |
| 09 | Cache LRU                     | `caching/lru`                                         | [docs](docs/caching/09-lru-cache.html) |
| 10 | Replicação com quórum         | `partitioning/quorum`                                 | [docs](docs/partitioning/10-quorum-replication.html) |
| 11 | Consenso com Raft             | `partitioning/raft`                                   | [docs](docs/partitioning/11-raft-consensus.html) |
| 12 | Lock distribuído              | `partitioning/distlock`                               | [docs](docs/partitioning/12-distributed-lock.html) |
| 13 | Fila com dead-letter queue    | `messaging/deadletter`                                | [docs](docs/messaging/13-dead-letter-queue.html) |
| 14 | Exactly-once em mensageria    | `messaging/exactlyonce`                               | [docs](docs/messaging/14-exactly-once.html) |
| 15 | Saga                          | `messaging/saga`                                      | [docs](docs/messaging/15-saga.html) |
| 16 | CQRS e event sourcing         | `messaging/eventsourcing`                             | [docs](docs/messaging/16-cqrs-event-sourcing.html) |
| 17 | Bloom filter                  | `storage/bloomfilter`                                 | [docs](docs/storage/17-bloom-filter.html) |
| 18 | LSM tree                      | `storage/lsmtree`                                     | [docs](docs/storage/18-lsm-tree.html) |
| 19 | Gossip e detecção de falhas   | `partitioning/gossip`                                 | [docs](docs/partitioning/19-gossip.html) |
| 20 | Two-phase commit              | `messaging/twophasecommit`                            | [docs](docs/messaging/20-two-phase-commit.html) |
| 21 | MVCC e níveis de isolamento   | `storage/mvcc`                                        | [docs](docs/storage/21-mvcc-isolation.html) |
| 22 | Log particionado e consumer groups | `messaging/partitionedlog`                       | [docs](docs/messaging/22-partitioned-log.html) |
| 23 | HyperLogLog e Count-Min Sketch | `storage/sketches`                                   | [docs](docs/storage/23-hyperloglog-count-min.html) |
| 24 | Merkle tree e anti-entropy    | `partitioning/merkle`                                 | [docs](docs/partitioning/24-merkle-anti-entropy.html) |
| 25 | Encurtador de URL             | `casestudies/urlshortener`                            | [docs](docs/casestudies/25-url-shortener.html) |
| 26 | CRDTs                         | `partitioning/crdt`                                   | [docs](docs/partitioning/26-crdts.html) |
| 27 | Replicação líder-seguidor     | `partitioning/replication`                            | [docs](docs/partitioning/27-leader-follower-replication.html) |
| 28 | Relógios lógicos: Lamport, vector e HLC | `partitioning/clocks`                                 | [docs](docs/partitioning/28-logical-clocks.html) |
| 29 | Sharding e resharding         | `partitioning/sharding`                               | [docs](docs/partitioning/29-sharding.html) |
| 30 | B+tree                        | `storage/btree`                                       | [docs](docs/storage/30-btree.html) |
| 31 | Timing wheel                  | `messaging/timingwheel`                               | [docs](docs/messaging/31-timing-wheel.html) |
| 32 | Backpressure e load shedding  | `resilience/backpressure`                             | [docs](docs/resilience/32-backpressure-load-shedding.html) |
| 33 | Feed de notícias              | `casestudies/newsfeed`                                | [docs](docs/casestudies/33-news-feed.html) |
| 34 | Chat e presença online        | `casestudies/chat`                                    | [docs](docs/casestudies/34-chat-presence.html) |
| 35 | Busca por proximidade         | `casestudies/geosearch`                               | [docs](docs/casestudies/35-proximity-search.html) |
| 36 | Leaderboard em tempo real     | `casestudies/leaderboard`                             | [docs](docs/casestudies/36-leaderboard.html) |
| 37 | Stream processing: janelas e watermarks | `dataprocessing/streaming`                            | [docs](docs/dataprocessing/37-stream-windows-watermarks.html) |
| 38 | Change data capture (CDC)     | `dataprocessing/cdc`                                  | [docs](docs/dataprocessing/38-change-data-capture.html) |
| 39 | Índice invertido e busca full-text | `storage/invertedindex`                               | [docs](docs/storage/39-inverted-index.html) |
| 40 | Erasure coding × replicação   | `storage/erasurecoding`                               | [docs](docs/storage/40-erasure-coding.html) |
| 41 | Sistema de pagamentos         | `casestudies/payments`                                | [docs](docs/casestudies/41-payment-system.html) |
| 42 | Reserva de ingressos          | `casestudies/ticketing`                               | [docs](docs/casestudies/42-ticket-booking.html) |
| 43 | MapReduce e processamento em lote | `dataprocessing/mapreduce`                            | [docs](docs/dataprocessing/43-mapreduce.html) |
| 44 | Armazenamento colunar e compressão | `dataprocessing/columnar`                             | [docs](docs/dataprocessing/44-columnar-storage.html) |
| 45 | CDN e cache na borda          | `traffic/cdn`                                         | [docs](docs/traffic/45-cdn-edge-cache.html) |
| 46 | Service discovery e balanceamento global | `traffic/discovery`                                   | [docs](docs/traffic/46-service-discovery.html) |
| 47 | Paxos                         | `partitioning/paxos`                                  | [docs](docs/partitioning/47-paxos.html) |
| 48 | Serviço de coordenação        | `partitioning/coordination`                           | [docs](docs/partitioning/48-coordination-service.html) |
| 49 | Autocomplete                  | `casestudies/autocomplete`                            | [docs](docs/casestudies/49-autocomplete.html) |
| 50 | Agendador distribuído de jobs | `casestudies/scheduler`                               | [docs](docs/casestudies/50-distributed-scheduler.html) |
| 51 | Web crawler                   | `casestudies/crawler`                                 | [docs](docs/casestudies/51-web-crawler.html) |
| 52 | Edição colaborativa           | `casestudies/collabedit`                              | [docs](docs/casestudies/52-collaborative-editing.html) |
| 53 | Latência de cauda em escala   | `traffic/taillatency`                                 | [docs](docs/traffic/53-tail-latency.html) |
| 54 | Modelos de consistência       | `partitioning/consistency`                            | [docs](docs/partitioning/54-consistency-models.html) |
| 55 | Métricas e séries temporais   | `observability/metrics`                               | [docs](docs/observability/55-metrics-timeseries.html) |
| 56 | Tracing distribuído           | `observability/tracing`                               | [docs](docs/observability/56-distributed-tracing.html) |
| 57 | Canary, feature flags e deploy progressivo | `resilience/progressivedelivery`                      | [docs](docs/resilience/57-progressive-delivery.html) |
| 58 | Object storage (estilo S3)    | `storage/objectstorage`                               | [docs](docs/storage/58-object-storage.html) |
| 59 | Sincronização de arquivos     | `casestudies/filesync`                                | [docs](docs/casestudies/59-file-sync.html) |
| 60 | Motor de ordens de bolsa      | `casestudies/exchange`                                | [docs](docs/casestudies/60-order-matching-engine.html) |
| 61 | Key-value store estilo Dynamo | `casestudies/kvstore`                                 | [docs](docs/casestudies/61-dynamo-kv-store.html) |
| 62 | Multi-região ativo-ativo      | `partitioning/multiregion`                            | [docs](docs/partitioning/62-multi-region.html) |
| 63 | Multi-tenancy e isolamento    | `resilience/multitenancy`                             | [docs](docs/resilience/63-multi-tenancy.html) |
| 64 | Busca vetorial (HNSW)         | `storage/vectorsearch`                                | [docs](docs/storage/64-vector-search.html) |
| 65 | Lakehouse e formato de tabela | `dataprocessing/lakehouse`                            | [docs](docs/dataprocessing/65-lakehouse-table-format.html) |
| 66 | Backup e recuperação de desastres | `storage/backup`                                      | [docs](docs/storage/66-backup-disaster-recovery.html) |
| 67 | Autenticação: sessão × JWT    | `traffic/auth`                                        | [docs](docs/traffic/67-session-vs-jwt.html) |
| 68 | Sistema de notificações       | `casestudies/notifications`                           | [docs](docs/casestudies/68-notification-system.html) |
| 69 | Connection pooling e head-of-line blocking | `traffic/connectionpool`                              | [docs](docs/traffic/69-connection-pooling.html) |
| 70 | Autoscaling                   | `resilience/autoscaling`                              | [docs](docs/resilience/70-autoscaling.html) |
| 71 | Rendezvous hashing e jump hash | `partitioning/hashing`                                | [docs](docs/partitioning/71-rendezvous-jump-hash.html) |
| 72 | Pipeline de logs              | `observability/logs`                                  | [docs](docs/observability/72-log-pipeline.html) |
| 73 | Matching de corridas          | `casestudies/ridematching`                            | [docs](docs/casestudies/73-ride-matching.html) |
| 74 | Streaming de vídeo            | `casestudies/videostreaming`                          | [docs](docs/casestudies/74-video-streaming.html) |
| 75 | Agregação de cliques de anúncios | `casestudies/adclicks`                                | [docs](docs/casestudies/75-ad-click-aggregation.html) |
| 76 | W-TinyLFU e admissão de cache | `caching/tinylfu`                                     | [docs](docs/caching/76-tinylfu.html) |
| 77 | Consistência e invalidação de cache | `caching/invalidation`                                | [docs](docs/caching/77-cache-invalidation.html) |
| 78 | Cluster de cache distribuído  | `caching/cachecluster`                                | [docs](docs/caching/78-cache-cluster.html) |
| 79 | Rate limiting distribuído entre gateways | `ratelimiting/distributed`                            | [docs](docs/ratelimiting/79-distributed-rate-limiting.html) |
| 80 | Pub/sub com fan-out e filtros | `messaging/pubsub`                                    | [docs](docs/messaging/80-pubsub.html) |
| 81 | Schema registry e evolução de eventos | `messaging/schemaregistry`                            | [docs](docs/messaging/81-schema-registry.html) |
| 82 | Execução durável (estilo Temporal) | `messaging/durableexecution`                          | [docs](docs/messaging/82-durable-execution.html) |
| 83 | Filas de prioridade, starvation e aging | `messaging/priorityqueue`                             | [docs](docs/messaging/83-priority-queues.html) |
| 84 | Chain replication (CRAQ)      | `partitioning/chainreplication`                       | [docs](docs/partitioning/84-chain-replication.html) |
| 85 | Tolerância a falhas bizantinas (PBFT) | `partitioning/bft`                                    | [docs](docs/partitioning/85-byzantine-fault-tolerance.html) |
| 86 | Snapshot distribuído (Chandy-Lamport) | `partitioning/snapshot`                               | [docs](docs/partitioning/86-distributed-snapshot.html) |
| 87 | Virtual actors (estilo Orleans) | `partitioning/actors`                                 | [docs](docs/partitioning/87-virtual-actors.html) |
| 88 | WAL e recuperação ARIES       | `storage/aries`                                       | [docs](docs/storage/88-wal-aries-recovery.html) |
| 89 | Cuckoo filter                 | `storage/cuckoo`                                      | [docs](docs/storage/89-cuckoo-filter.html) |
| 90 | Otimizador de consultas (custo, joins, estatísticas) | `storage/queryoptimizer`                              | [docs](docs/storage/90-query-optimizer.html) |
| 91 | Processamento de grafos / PageRank (Pregel) | `dataprocessing/pregel`                               | [docs](docs/dataprocessing/91-graph-processing.html) |
| 92 | Chaos engineering             | `resilience/chaos`                                    | [docs](docs/resilience/92-chaos-engineering.html) |
| 93 | API gateway e BFF             | `traffic/apigateway`                                  | [docs](docs/traffic/93-api-gateway.html) |
| 94 | Autorização: RBAC × ABAC × ReBAC (Zanzibar) | `traffic/authorization`                               | [docs](docs/traffic/94-authorization-zanzibar.html) |
| 95 | SLOs, error budgets e alertas | `observability/slo`                                   | [docs](docs/observability/95-slo-error-budgets.html) |
| 96 | Mapas e rotas (Dijkstra, A*, contraction hierarchies) | `casestudies/routing`                                 | [docs](docs/casestudies/96-maps-routing.html) |
| 97 | Motor de busca de ponta a ponta | `casestudies/searchengine`                            | [docs](docs/casestudies/97-search-engine.html) |
| 98 | Sistema de recomendação       | `casestudies/recommendation`                          | [docs](docs/casestudies/98-recommendation-system.html) |
| 99 | Servidor de jogo multiplayer  | `casestudies/gameserver`                              | [docs](docs/casestudies/99-multiplayer-game-server.html) |
| 100 | Servindo LLMs: batching contínuo e KV cache | `casestudies/llmserving`                              | [docs](docs/casestudies/100-llm-serving.html) |

## Estrutura

```
src/main/java/systemdesign/
├── Launcher.java        ponto de entrada único: registra todos os exemplos
├── common/              helpers compartilhados pelas demos (Console)
├── ratelimiting/        01–03, 79  (+ common/ com Clock, FakeClock, RateLimiter, ApiGateway)
├── partitioning/        04, 10–12, 19, 24, 26–29, 47–48, 54, 62, 71, 84–87  particionamento e replicação
├── traffic/             05, 45–46, 53, 67, 69, 93–94
├── resilience/          06–08, 32, 57, 63, 70, 92
├── caching/             09, 76–78
├── messaging/           13–16, 20, 22, 31, 80–83
├── storage/             17–18, 21, 23, 30, 39–40, 58, 64, 66, 88–90
├── dataprocessing/      37–38, 43–44, 65, 91  stream, CDC, lote, colunar, lakehouse e grafos
├── observability/       55–56, 72, 95  métricas, tracing, logs e SLOs
└── casestudies/         25, 33–36, 41–42, 49–52, 59–61, 68, 73–75, 96–100  estudos de caso de ponta a ponta
docs/
├── index.html           índice do caderno
└── <categoria>/         uma pasta por grupo, mesmos nomes de src/main/java/systemdesign
    └── NN-nome.html     uma página por exemplo
```

As categorias seguem as seções de `docs/index.html`.

### Adicionando um exemplo novo

1. Crie o pacote em `src/main/java/systemdesign/<categoria>/<exemplo>/` com as classes e uma `XxxDemo` com `main`.
2. Registre uma linha em `Launcher.EXAMPLES`.
3. Crie `docs/<categoria>/NN-nome.html` (links para outras páginas com `../<categoria>/`, índice em `../index.html`) e adicione o card em `docs/index.html`.
4. Adicione a linha na tabela acima.
5. Rode `python3 scripts/check_docs.py` antes do commit.
