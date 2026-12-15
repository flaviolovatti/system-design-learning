# Caderno de System Design

Padrões de system design implementados em Java puro, sem dependências. Cada exemplo tem:

- uma **demo executável** (`XxxDemo.java`) que roda cenários e imprime o que acontece passo a passo;
- uma **página em `docs/`** com o fluxo em diagramas, simulador, trade-offs e perguntas de entrevista.

Abra [`docs/index.html`](docs/index.html) no navegador para ver o caderno completo.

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

## Exemplos

| #  | Exemplo                       | Código                                                | Diagrama |
|----|-------------------------------|-------------------------------------------------------|----------|
| 01 | Rate limiter: token bucket    | `ratelimiting/tokenbucket`                            | [docs](docs/01-rate-limiter-token-bucket.html) |
| 02 | Rate limiter: sliding window  | `ratelimiting/slidingwindow`                          | [docs](docs/02-rate-limiter-sliding-window.html) |
| 03 | Rate limiter: leaky bucket    | `ratelimiting/leakybucket`                            | [docs](docs/03-rate-limiter-leaky-bucket.html) |
| 04 | Consistent hashing            | `partitioning/consistenthashing`                      | [docs](docs/04-consistent-hashing.html) |
| 05 | Load balancer                 | `traffic/loadbalancer`                                | [docs](docs/05-load-balancer.html) |
| 06 | Circuit breaker               | `resilience/circuitbreaker`                           | [docs](docs/06-circuit-breaker.html) |
| 07 | Bulkhead                      | `resilience/bulkhead`                                 | [docs](docs/07-bulkhead.html) |
| 08 | Retry com backoff             | `resilience/retry`                                    | [docs](docs/08-retry-backoff.html) |
| 09 | Cache LRU                     | `caching/lru`                                         | [docs](docs/09-lru-cache.html) |
| 10 | Replicação com quórum         | `partitioning/quorum`                                 | [docs](docs/10-quorum-replication.html) |
| 11 | Consenso com Raft             | `partitioning/raft`                                   | [docs](docs/11-raft-consensus.html) |
| 12 | Lock distribuído              | `partitioning/distlock`                               | [docs](docs/12-distributed-lock.html) |
| 13 | Fila com dead-letter queue    | `messaging/deadletter`                                | [docs](docs/13-dead-letter-queue.html) |
| 14 | Exactly-once em mensageria    | `messaging/exactlyonce`                               | [docs](docs/14-exactly-once.html) |
| 15 | Saga                          | `messaging/saga`                                      | [docs](docs/15-saga.html) |
| 16 | CQRS e event sourcing         | `messaging/eventsourcing`                             | [docs](docs/16-cqrs-event-sourcing.html) |
| 17 | Bloom filter                  | `storage/bloomfilter`                                 | [docs](docs/17-bloom-filter.html) |
| 18 | LSM tree                      | `storage/lsmtree`                                     | [docs](docs/18-lsm-tree.html) |
| 19 | Gossip e detecção de falhas   | `partitioning/gossip`                                 | [docs](docs/19-gossip.html) |
| 20 | Two-phase commit              | `messaging/twophasecommit`                            | [docs](docs/20-two-phase-commit.html) |
| 21 | MVCC e níveis de isolamento   | `storage/mvcc`                                        | [docs](docs/21-mvcc-isolation.html) |
| 22 | Log particionado e consumer groups | `messaging/partitionedlog`                       | [docs](docs/22-partitioned-log.html) |
| 23 | HyperLogLog e Count-Min Sketch | `storage/sketches`                                   | [docs](docs/23-hyperloglog-count-min.html) |
| 24 | Merkle tree e anti-entropy    | `partitioning/merkle`                                 | [docs](docs/24-merkle-anti-entropy.html) |
| 25 | Encurtador de URL             | `casestudies/urlshortener`                            | [docs](docs/25-url-shortener.html) |
| 26 | CRDTs                         | `partitioning/crdt`                                   | [docs](docs/26-crdts.html) |
| 27 | Replicação líder-seguidor     | `partitioning/replication`                            | [docs](docs/27-leader-follower-replication.html) |
| 28 | Relógios lógicos (Lamport e HLC) | `partitioning/clocks`                                 | [docs](docs/28-logical-clocks.html) |
| 29 | Sharding e resharding         | `partitioning/sharding`                               | [docs](docs/29-sharding.html) |
| 30 | B+tree                        | `storage/btree`                                       | [docs](docs/30-btree.html) |
| 31 | Timing wheel                  | `messaging/timingwheel`                               | [docs](docs/31-timing-wheel.html) |
| 32 | Backpressure e load shedding  | `resilience/backpressure`                             | [docs](docs/32-backpressure-load-shedding.html) |
| 33 | Feed de notícias              | `casestudies/newsfeed`                                | [docs](docs/33-news-feed.html) |
| 34 | Chat e presença online        | `casestudies/chat`                                    | [docs](docs/34-chat-presence.html) |
| 35 | Busca por proximidade         | `casestudies/geosearch`                               | [docs](docs/35-proximity-search.html) |
| 36 | Leaderboard em tempo real     | `casestudies/leaderboard`                             | [docs](docs/36-leaderboard.html) |
| 37 | Stream processing: janelas e watermarks | `dataprocessing/streaming`                            | [docs](docs/37-stream-windows-watermarks.html) |
| 38 | Change data capture (CDC)     | `dataprocessing/cdc`                                  | [docs](docs/38-change-data-capture.html) |
| 39 | Índice invertido e busca full-text | `storage/invertedindex`                               | [docs](docs/39-inverted-index.html) |
| 40 | Erasure coding × replicação   | `storage/erasurecoding`                               | [docs](docs/40-erasure-coding.html) |
| 41 | Sistema de pagamentos         | `casestudies/payments`                                | [docs](docs/41-payment-system.html) |
| 42 | Reserva de ingressos          | `casestudies/ticketing`                               | [docs](docs/42-ticket-booking.html) |
| 43 | MapReduce e processamento em lote | `dataprocessing/mapreduce`                            | [docs](docs/43-mapreduce.html) |
| 44 | Armazenamento colunar e compressão | `dataprocessing/columnar`                             | [docs](docs/44-columnar-storage.html) |
| 45 | CDN e cache na borda          | `traffic/cdn`                                         | [docs](docs/45-cdn-edge-cache.html) |
| 46 | Service discovery e balanceamento global | `traffic/discovery`                                   | [docs](docs/46-service-discovery.html) |
| 47 | Paxos                         | `partitioning/paxos`                                  | [docs](docs/47-paxos.html) |
| 48 | Serviço de coordenação        | `partitioning/coordination`                           | [docs](docs/48-coordination-service.html) |
| 49 | Autocomplete                  | `casestudies/autocomplete`                            | [docs](docs/49-autocomplete.html) |
| 50 | Agendador distribuído de jobs | `casestudies/scheduler`                               | [docs](docs/50-distributed-scheduler.html) |
| 51 | Web crawler                   | `casestudies/crawler`                                 | [docs](docs/51-web-crawler.html) |
| 52 | Edição colaborativa           | `casestudies/collabedit`                              | [docs](docs/52-collaborative-editing.html) |
| 53 | Latência de cauda em escala   | `traffic/taillatency`                                 | [docs](docs/53-tail-latency.html) |
| 54 | Modelos de consistência       | `partitioning/consistency`                            | [docs](docs/54-consistency-models.html) |
| 55 | Métricas e séries temporais   | `observability/metrics`                               | [docs](docs/55-metrics-timeseries.html) |
| 56 | Tracing distribuído           | `observability/tracing`                               | [docs](docs/56-distributed-tracing.html) |
| 57 | Canary, feature flags e deploy progressivo | `resilience/progressivedelivery`                      | [docs](docs/57-progressive-delivery.html) |
| 58 | Object storage (estilo S3)    | `storage/objectstorage`                               | [docs](docs/58-object-storage.html) |
| 59 | Sincronização de arquivos     | `casestudies/filesync`                                | [docs](docs/59-file-sync.html) |
| 60 | Motor de ordens de bolsa      | `casestudies/exchange`                                | [docs](docs/60-order-matching-engine.html) |
| 61 | Key-value store estilo Dynamo | `casestudies/kvstore`                                 | [docs](docs/61-dynamo-kv-store.html) |
| 62 | Multi-região ativo-ativo      | `partitioning/multiregion`                            | [docs](docs/62-multi-region.html) |
| 63 | Multi-tenancy e isolamento    | `resilience/multitenancy`                             | [docs](docs/63-multi-tenancy.html) |
| 64 | Busca vetorial (HNSW)         | `storage/vectorsearch`                                | [docs](docs/64-vector-search.html) |
| 65 | Lakehouse e formato de tabela | `dataprocessing/lakehouse`                            | [docs](docs/65-lakehouse-table-format.html) |
| 66 | Backup e recuperação de desastres | `storage/backup`                                      | [docs](docs/66-backup-disaster-recovery.html) |
| 67 | Autenticação: sessão × JWT    | `traffic/auth`                                        | [docs](docs/67-session-vs-jwt.html) |
| 68 | Sistema de notificações       | `casestudies/notifications`                           | [docs](docs/68-notification-system.html) |
| 69 | Connection pooling e head-of-line blocking | `traffic/connectionpool`                              | [docs](docs/69-connection-pooling.html) |
| 70 | Autoscaling                   | `resilience/autoscaling`                              | [docs](docs/70-autoscaling.html) |
| 71 | Rendezvous hashing e jump hash | `partitioning/hashing`                                | [docs](docs/71-rendezvous-jump-hash.html) |
| 72 | Pipeline de logs              | `observability/logs`                                  | [docs](docs/72-log-pipeline.html) |
| 73 | Matching de corridas          | `casestudies/ridematching`                            | [docs](docs/73-ride-matching.html) |
| 74 | Streaming de vídeo            | `casestudies/videostreaming`                          | [docs](docs/74-video-streaming.html) |
| 75 | Agregação de cliques de anúncios | `casestudies/adclicks`                                | [docs](docs/75-ad-click-aggregation.html) |
| 76 | W-TinyLFU e admissão de cache | `caching/tinylfu`                                     | [docs](docs/76-tinylfu.html) |
| 77 | Consistência e invalidação de cache | `caching/invalidation`                                | [docs](docs/77-cache-invalidation.html) |
| 78 | Cluster de cache distribuído  | `caching/cachecluster`                                | [docs](docs/78-cache-cluster.html) |
| 79 | Rate limiting distribuído entre gateways | `ratelimiting/distributed`                            | [docs](docs/79-distributed-rate-limiting.html) |
| 80 | Pub/sub com fan-out e filtros | `messaging/pubsub`                                    | [docs](docs/80-pubsub.html) |

## Estrutura

```
src/main/java/systemdesign/
├── Launcher.java        ponto de entrada único: registra todos os exemplos
├── common/              helpers compartilhados pelas demos (Console)
├── ratelimiting/        01–03  (+ common/ com Clock, FakeClock, RateLimiter, ApiGateway)
├── partitioning/        04, 10–12, 19, 24, 26–29, 47–48, 54  particionamento e replicação
├── traffic/             05, 45–46, 53
├── resilience/          06–08, 32, 57
├── caching/             09
├── messaging/           13–16, 20, 22, 31
├── storage/             17–18, 21, 23, 30, 39–40, 58
├── dataprocessing/      37–38, 43–44  stream, CDC, lote e colunar
├── observability/       55–56  métricas e tracing
└── casestudies/         25, 33–36, 41–42, 49–52, 59–60  estudos de caso de ponta a ponta
docs/
├── index.html           índice do caderno
└── NN-nome.html         uma página por exemplo
```

As categorias seguem as seções de `docs/index.html`.

### Adicionando um exemplo novo

1. Crie o pacote em `src/main/java/systemdesign/<categoria>/<exemplo>/` com as classes e uma `XxxDemo` com `main`.
2. Registre uma linha em `Launcher.EXAMPLES`.
3. Crie `docs/NN-nome.html` e adicione o card em `docs/index.html`.
4. Adicione a linha na tabela acima.
