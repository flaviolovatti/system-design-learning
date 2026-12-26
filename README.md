# Caderno de System Design

Este é um de cinco cadernos de estudo. A [Trilha dos cadernos](https://flaviolovatti.github.io/) diz por onde começar e onde um continua o outro.

Padrões de system design implementados em Java puro, sem dependências. Cada exemplo tem:

- uma **demo executável** (`XxxDemo.java`) que roda cenários e imprime o que acontece passo a passo;
- uma **página em `docs/`** com o fluxo em diagramas, simulador, trade-offs e perguntas de entrevista.

Veja o [caderno publicado](https://flaviolovatti.github.io/system-design-learning/) ou, localmente, abra `docs/index.html` no navegador.

## Onde cada tema mora

Este caderno é um de cinco, e cada um tem o seu recorte:

- [**design-pattern-learning**](https://github.com/flaviolovatti/design-pattern-learning): padrões dentro de um processo, isto é, como organizar classes e objetos (GoF, padrões de aplicação do Fowler, princípios, idiomas, concorrência local, cliente de API e UI).
- [**software-architecture-learning**](https://github.com/flaviolovatti/software-architecture-learning): decisões e estrutura de um sistema e dos times (estilos, DDD, migração, testes, registros de decisão e conectividade bancária).
- **system-design-learning** (este caderno): o que acontece entre várias máquinas e em escala (dados, consistência, tráfego, observabilidade e estudos de caso).
- [**api-design-learning**](https://github.com/flaviolovatti/api-design-learning): o contrato de uma API visto de fora (recursos, formatos, semântica HTTP, gRPC e GraphQL, erros e evolução).
- [**security-learning**](https://github.com/flaviolovatti/security-learning): o que pode dar errado de propósito (identidade e tokens, identidade de workload, chaves e segredos, ameaças e cadeia de suprimentos).

Quando um tema aparece em mais de um caderno, ele tem uma casa, onde recebe o tratamento completo. Nos outros fica uma seção curta, com link para a casa. Os vizinhos de cada exemplo, inclusive os de outros cadernos, estão na seção *Vizinhos* de cada página.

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

Na IDE, abra a pasta como projeto Maven (pelo `pom.xml`) e rode o `main` de qualquer `XxxDemo`. A saída das demos é em UTF-8; se os acentos saírem quebrados no terminal, rode com `-Dstdout.encoding=UTF-8`.

## Conferindo as páginas

As páginas são HTML estático, e os trechos de código e as saídas que elas mostram são cópias. Um script confere que elas continuam em dia com o código e entre si (Launcher, navegação de cada grupo, índice, README, links e, com `--run`, as saídas das demos):

```bash
python3 scripts/check_docs.py              # conferências estáticas
python3 scripts/check_docs.py --run        # também compila e compara as saídas mostradas com as das demos
python3 scripts/check_docs.py --siblings   # também os links para os outros quatro cadernos, clonados ao lado
scripts/run_all.sh                         # roda todas as demos e falha se alguma der erro
scripts/run_all.sh 2 4                     # só a parte 2 de 4, como no CI
```

O GitHub Actions (`.github/workflows/check.yml`) roda, a cada push, as conferências estáticas e o `run_all.sh` dividido em quatro jobs paralelos. O `--run` e o `--siblings` ficam para rodar localmente.

## Exemplos

| # | Exemplo | Grupo | Cenário | Código | Página |
|---|---|---|---|---|---|
| 01 | Rate limiter: token bucket | Rate limiting | Uma API que aceita rajadas até a capacidade e responde 429 sem token | `ratelimiting/tokenbucket` | [página](docs/ratelimiting/01-rate-limiter-token-bucket.html) |
| 02 | Rate limiter: sliding window | Rate limiting | Um limite de N requisições nos últimos W segundos, sem o pico na borda da janela fixa | `ratelimiting/slidingwindow` | [página](docs/ratelimiting/02-rate-limiter-sliding-window.html) |
| 03 | Rate limiter: leaky bucket | Rate limiting | Um backend protegido por vazão constante: excesso recusado ou enfileirado | `ratelimiting/leakybucket` | [página](docs/ratelimiting/03-rate-limiter-leaky-bucket.html) |
| 04 | Consistent hashing | Particionamento e replicação | Chaves distribuídas num anel que ganha e perde nós | `partitioning/consistenthashing` | [página](docs/partitioning/04-consistent-hashing.html) |
| 05 | Load balancer | Tráfego | Cinco estratégias de balanceamento comparadas por latência num simulador de filas | `traffic/loadbalancer` | [página](docs/traffic/05-load-balancer.html) |
| 06 | Circuit breaker | Resiliência | Uma dependência que falha em cascata e o /catalog que volta a ser atendido | `resilience/circuitbreaker` | [página](docs/resilience/06-circuit-breaker.html) |
| 07 | Bulkhead | Resiliência | A mesma cascata do 06 contida por compartimentos por dependência | `resilience/bulkhead` | [página](docs/resilience/07-bulkhead.html) |
| 08 | Retry com backoff | Resiliência | Clientes que repetem chamadas sem efeito manada nem amplificação entre camadas | `resilience/retry` | [página](docs/resilience/08-retry-backoff.html) |
| 09 | Cache LRU | Cache | Um cache de tamanho fixo com políticas de remoção e de escrita comparadas | `caching/lru` | [página](docs/caching/09-lru-cache.html) |
| 10 | Replicação com quórum | Particionamento e replicação | Leituras e escritas com N, R e W sobre o anel do 04 | `partitioning/quorum` | [página](docs/partitioning/10-quorum-replication.html) |
| 11 | Consenso com Raft | Particionamento e replicação | Um cluster Raft sob crash, partição e caos, com um verificador de segurança | `partitioning/raft` | [página](docs/partitioning/11-raft-consensus.html) |
| 12 | Lock distribuído | Particionamento e replicação | Dois processos que acreditam ter o mesmo lock, e o fencing token que resolve | `partitioning/distlock` | [página](docs/partitioning/12-distributed-lock.html) |
| 13 | Fila com dead-letter queue | Mensageria | Uma fila com mensagens venenosas, duplicatas e redrive | `messaging/deadletter` | [página](docs/messaging/13-dead-letter-queue.html) |
| 14 | Exactly-once em mensageria | Mensageria | Um pedido gravado e publicado uma única vez, mesmo com quedas | `messaging/exactlyonce` | [página](docs/messaging/14-exactly-once.html) |
| 15 | Saga | Mensageria | Um pedido que atravessa vários serviços e se desfaz por compensação | `messaging/saga` | [página](docs/messaging/15-saga.html) |
| 16 | CQRS e event sourcing | Mensageria | Uma conta cujo estado é a soma dos seus eventos, com projeções e snapshots | `messaging/eventsourcing` | [página](docs/messaging/16-cqrs-event-sourcing.html) |
| 17 | Bloom filter | Armazenamento | Consultas "com certeza não" que poupam o disco | `storage/bloomfilter` | [página](docs/storage/17-bloom-filter.html) |
| 18 | LSM tree | Armazenamento | Um motor de armazenamento com WAL, memtable e SSTables que compactam | `storage/lsmtree` | [página](docs/storage/18-lsm-tree.html) |
| 19 | Gossip e detecção de falhas | Particionamento e replicação | Um cluster sem coordenador que descobre membros e detecta falhas | `partitioning/gossip` | [página](docs/partitioning/19-gossip.html) |
| 20 | Two-phase commit | Mensageria | Um commit atômico entre participantes e o coordenador que cai | `messaging/twophasecommit` | [página](docs/messaging/20-two-phase-commit.html) |
| 21 | MVCC e níveis de isolamento | Armazenamento | As anomalias de cada nível de isolamento sobre versões de linhas | `storage/mvcc` | [página](docs/storage/21-mvcc-isolation.html) |
| 22 | Log particionado e consumer groups | Mensageria | Um log particionado consumido por grupos, com rebalance e crash | `messaging/partitionedlog` | [página](docs/messaging/22-partitioned-log.html) |
| 23 | HyperLogLog e Count-Min Sketch | Armazenamento | Distintos e frequências em memória fixa sobre um fluxo grande | `storage/sketches` | [página](docs/storage/23-hyperloglog-count-min.html) |
| 24 | Merkle tree e anti-entropy | Particionamento e replicação | Réplicas que divergem em silêncio e se reparam comparando hashes | `partitioning/merkle` | [página](docs/partitioning/24-merkle-anti-entropy.html) |
| 25 | Encurtador de URL | Estudos de caso | Um encurtador de URL de ponta a ponta | `casestudies/urlshortener` | [página](docs/casestudies/25-url-shortener.html) |
| 26 | CRDTs | Particionamento e replicação | Réplicas que aceitam escrita sem coordenação e convergem | `partitioning/crdt` | [página](docs/partitioning/26-crdts.html) |
| 27 | Replicação líder-seguidor | Particionamento e replicação | Um líder com seguidores atrasados, failover e split brain | `partitioning/replication` | [página](docs/partitioning/27-leader-follower-replication.html) |
| 28 | Relógios lógicos: Lamport, vector e HLC | Particionamento e replicação | Mensagens que os relógios físicos invertem, ordenadas por relógios lógicos | `partitioning/clocks` | [página](docs/partitioning/28-logical-clocks.html) |
| 29 | Sharding e resharding | Particionamento e replicação | Dados divididos em shards, com chave quente e migração online | `partitioning/sharding` | [página](docs/partitioning/29-sharding.html) |
| 30 | B+tree | Armazenamento | Um índice em páginas de 8 KB que cresce com splits | `storage/btree` | [página](docs/storage/30-btree.html) |
| 31 | Timing wheel | Mensageria | Milhões de timers quase sempre cancelados | `messaging/timingwheel` | [página](docs/messaging/31-timing-wheel.html) |
| 32 | Backpressure e load shedding | Resiliência | Um serviço acima da capacidade que escolhe o que descartar | `resilience/backpressure` | [página](docs/resilience/32-backpressure-load-shedding.html) |
| 33 | Feed de notícias | Estudos de caso | Um feed de notícias com celebridades e cauda longa de seguidores | `casestudies/newsfeed` | [página](docs/casestudies/33-news-feed.html) |
| 34 | Chat e presença online | Estudos de caso | Um chat com presença online, entrega confirmada e reconexão em massa | `casestudies/chat` | [página](docs/casestudies/34-chat-presence.html) |
| 35 | Busca por proximidade | Estudos de caso | Motoristas próximos de um ponto, com geohash e quadtree | `casestudies/geosearch` | [página](docs/casestudies/35-proximity-search.html) |
| 36 | Leaderboard em tempo real | Estudos de caso | Top-N e "minha posição" entre 1 milhão de jogadores | `casestudies/leaderboard` | [página](docs/casestudies/36-leaderboard.html) |
| 37 | Stream processing: janelas e watermarks | Processamento de dados | Eventos atrasados agregados em janelas pelo tempo do evento | `dataprocessing/streaming` | [página](docs/dataprocessing/37-stream-windows-watermarks.html) |
| 38 | Change data capture (CDC) | Processamento de dados | Mudanças do banco publicadas sem dupla escrita | `dataprocessing/cdc` | [página](docs/dataprocessing/38-change-data-capture.html) |
| 39 | Índice invertido e busca full-text | Armazenamento | Uma busca full-text com análise de texto e ranking | `storage/invertedindex` | [página](docs/storage/39-inverted-index.html) |
| 40 | Erasure coding × replicação | Armazenamento | Dados protegidos com Reed-Solomon em vez de três cópias | `storage/erasurecoding` | [página](docs/storage/40-erasure-coding.html) |
| 41 | Sistema de pagamentos | Estudos de caso | Pagamentos com partidas dobradas, idempotência e conciliação | `casestudies/payments` | [página](docs/casestudies/41-payment-system.html) |
| 42 | Reserva de ingressos | Estudos de caso | Assentos vendidos sem duplicar, com hold, sala de espera e robôs | `casestudies/ticketing` | [página](docs/casestudies/42-ticket-booking.html) |
| 43 | MapReduce e processamento em lote | Processamento de dados | Um job MapReduce de verdade sobre 1 milhão de linhas | `dataprocessing/mapreduce` | [página](docs/dataprocessing/43-mapreduce.html) |
| 44 | Armazenamento colunar e compressão | Processamento de dados | Uma tabela de 102 MB comprimida coluna a coluna | `dataprocessing/columnar` | [página](docs/dataprocessing/44-columnar-storage.html) |
| 45 | CDN e cache na borda | Tráfego | Conteúdo servido da borda, com TTL, stale e origin shield | `traffic/cdn` | [página](docs/traffic/45-cdn-edge-cache.html) |
| 46 | Service discovery e balanceamento global | Tráfego | Instâncias que se registram, saem com drenagem e falham entre regiões | `traffic/discovery` | [página](docs/traffic/46-service-discovery.html) |
| 47 | Paxos | Particionamento e replicação | Um valor acordado por Paxos sob duelo de proposers e caos | `partitioning/paxos` | [página](docs/partitioning/47-paxos.html) |
| 48 | Serviço de coordenação (estilo ZooKeeper) | Particionamento e replicação | Eleição, configuração e locks sobre znodes com watches | `partitioning/coordination` | [página](docs/partitioning/48-coordination-service.html) |
| 49 | Autocomplete | Estudos de caso | Sugestões a cada tecla com trie e top-k por nó | `casestudies/autocomplete` | [página](docs/casestudies/49-autocomplete.html) |
| 50 | Agendador distribuído de jobs | Estudos de caso | Jobs agendados que rodam uma vez, mesmo com vários nós | `casestudies/scheduler` | [página](docs/casestudies/50-distributed-scheduler.html) |
| 51 | Web crawler | Estudos de caso | Um crawler numa web sintética, com politeness e armadilhas | `casestudies/crawler` | [página](docs/casestudies/51-web-crawler.html) |
| 52 | Edição colaborativa | Estudos de caso | Um documento editado por várias pessoas ao mesmo tempo, com OT e CRDT | `casestudies/collabedit` | [página](docs/casestudies/52-collaborative-editing.html) |
| 53 | Latência de cauda em escala | Tráfego | Um fan-out para 100 shards em que o p99 vira mediana | `traffic/taillatency` | [página](docs/traffic/53-tail-latency.html) |
| 54 | Modelos de consistência na prática | Particionamento e replicação | Seis implementações postas à prova por um verificador de linearizabilidade | `partitioning/consistency` | [página](docs/partitioning/54-consistency-models.html) |
| 55 | Métricas e séries temporais | Observabilidade | Métricas em séries temporais, com histogramas, compressão e cardinalidade | `observability/metrics` | [página](docs/observability/55-metrics-timeseries.html) |
| 56 | Tracing distribuído | Observabilidade | Uma requisição rastreada por vários serviços, com amostragem | `observability/tracing` | [página](docs/observability/56-distributed-tracing.html) |
| 57 | Canary, feature flags e deploy progressivo | Resiliência | Uma versão nova liberada aos poucos, com canary e feature flags | `resilience/progressivedelivery` | [página](docs/resilience/57-progressive-delivery.html) |
| 58 | Object storage (estilo S3) | Armazenamento | Objetos guardados como metadados e chunks imutáveis | `storage/objectstorage` | [página](docs/storage/58-object-storage.html) |
| 59 | Sincronização de arquivos | Estudos de caso | Arquivos sincronizados entre dispositivos, no estilo Dropbox | `casestudies/filesync` | [página](docs/casestudies/59-file-sync.html) |
| 60 | Motor de ordens de bolsa | Estudos de caso | Um livro de ordens com prioridade preço-tempo e sequenciador | `casestudies/exchange` | [página](docs/casestudies/60-order-matching-engine.html) |
| 61 | Key-value store distribuído (estilo Dynamo) | Estudos de caso | As peças do caderno juntas num key-value store no estilo Dynamo | `casestudies/kvstore` | [página](docs/casestudies/61-dynamo-kv-store.html) |
| 62 | Multi-região ativo-ativo | Particionamento e replicação | Escritas aceitas em várias regiões ao mesmo tempo | `partitioning/multiregion` | [página](docs/partitioning/62-multi-region.html) |
| 63 | Multi-tenancy e isolamento | Resiliência | Tenants que dividem a plataforma sem o vizinho barulhento | `resilience/multitenancy` | [página](docs/resilience/63-multi-tenancy.html) |
| 64 | Busca vetorial (HNSW) | Armazenamento | Vizinhos mais próximos em alta dimensão, com HNSW | `storage/vectorsearch` | [página](docs/storage/64-vector-search.html) |
| 65 | Lakehouse e formato de tabela | Processamento de dados | Tabelas sobre arquivos imutáveis num lago de dados | `dataprocessing/lakehouse` | [página](docs/dataprocessing/65-lakehouse-table-format.html) |
| 66 | Backup e recuperação de desastres | Armazenamento | Um DELETE, um ransomware e uma corrupção silenciosa, com RPO e RTO medidos | `storage/backup` | [página](docs/storage/66-backup-disaster-recovery.html) |
| 67 | Autenticação: sessão × JWT | Tráfego | Login com sessão no servidor × token assinado | `traffic/auth` | [página](docs/traffic/67-session-vs-jwt.html) |
| 68 | Sistema de notificações | Estudos de caso | Notificações sem duplicar, agrupadas e dentro da cota do provedor | `casestudies/notifications` | [página](docs/casestudies/68-notification-system.html) |
| 69 | Connection pooling e head-of-line blocking | Tráfego | Conexões reaproveitadas, pool dimensionado e head-of-line blocking | `traffic/connectionpool` | [página](docs/traffic/69-connection-pooling.html) |
| 70 | Autoscaling | Resiliência | Um dia de frota escalando minuto a minuto | `resilience/autoscaling` | [página](docs/resilience/70-autoscaling.html) |
| 71 | Rendezvous hashing e jump hash | Particionamento e replicação | Cinco formas de mapear chaves para nós, medidas com 1 milhão de chaves | `partitioning/hashing` | [página](docs/partitioning/71-rendezvous-jump-hash.html) |
| 72 | Pipeline de logs | Observabilidade | Logs do serviço ao armazenamento durante o pico de um incidente | `observability/logs` | [página](docs/observability/72-log-pipeline.html) |
| 73 | Matching de corridas | Estudos de caso | Corridas casadas com motoristas, com reserva atômica e preço dinâmico | `casestudies/ridematching` | [página](docs/casestudies/73-ride-matching.html) |
| 74 | Streaming de vídeo | Estudos de caso | Vídeo do upload à reprodução, com bitrate adaptativo | `casestudies/videostreaming` | [página](docs/casestudies/74-video-streaming.html) |
| 75 | Agregação de cliques de anúncios | Estudos de caso | Cliques de anúncios para cobrança exata e painel ao vivo | `casestudies/adclicks` | [página](docs/casestudies/75-ad-click-aggregation.html) |
| 76 | W-TinyLFU e admissão de cache | Cache | Políticas de admissão de cache em quatro traços de 1 milhão de acessos | `caching/tinylfu` | [página](docs/caching/76-tinylfu.html) |
| 77 | Consistência e invalidação de cache | Cache | Por quanto tempo o cache mente depois de uma escrita | `caching/invalidation` | [página](docs/caching/77-cache-invalidation.html) |
| 78 | Cluster de cache distribuído | Cache | Um cluster de 8 nós de cache na frente de um banco | `caching/cachecluster` | [página](docs/caching/78-cache-cluster.html) |
| 79 | Rate limiting distribuído entre gateways | Rate limiting | Um limite global aplicado por vários gateways | `ratelimiting/distributed` | [página](docs/ratelimiting/79-distributed-rate-limiting.html) |
| 80 | Pub/sub com fan-out e filtros | Mensageria | Um tópico com assinaturas filtradas e um assinante lento | `messaging/pubsub` | [página](docs/messaging/80-pubsub.html) |
| 81 | Schema registry e evolução de eventos | Mensageria | Eventos que mudam de schema sem quebrar produtores e consumidores | `messaging/schemaregistry` | [página](docs/messaging/81-schema-registry.html) |
| 82 | Execução durável (estilo Temporal) | Mensageria | Um workflow que sobrevive à queda do worker sem refazer passos | `messaging/durableexecution` | [página](docs/messaging/82-durable-execution.html) |
| 83 | Filas de prioridade, starvation e aging | Mensageria | Filas com prioridade em que a baixa não morre de fome | `messaging/priorityqueue` | [página](docs/messaging/83-priority-queues.html) |
| 84 | Chain replication (CRAQ) | Particionamento e replicação | Réplicas em cadeia, com leitura no tail ou local no CRAQ | `partitioning/chainreplication` | [página](docs/partitioning/84-chain-replication.html) |
| 85 | Tolerância a falhas bizantinas (PBFT) | Particionamento e replicação | Consenso com nós que mentem | `partitioning/bft` | [página](docs/partitioning/85-byzantine-fault-tolerance.html) |
| 86 | Snapshot distribuído (Chandy-Lamport) | Particionamento e replicação | Um total consistente de contas em movimento, com Chandy-Lamport | `partitioning/snapshot` | [página](docs/partitioning/86-distributed-snapshot.html) |
| 87 | Atores virtuais (estilo Orleans) | Particionamento e replicação | Atores ativados sob demanda, no estilo Orleans | `partitioning/actors` | [página](docs/partitioning/87-virtual-actors.html) |
| 88 | WAL e recuperação ARIES | Armazenamento | Um banco que se recupera de 40 crashes pelo WAL | `storage/aries` | [página](docs/storage/88-wal-aries-recovery.html) |
| 89 | Cuckoo filter | Armazenamento | Um filtro de pertinência que aceita remoção | `storage/cuckoo` | [página](docs/storage/89-cuckoo-filter.html) |
| 90 | Otimizador de consultas (custo, joins, estatísticas) | Armazenamento | Uma consulta SQL transformada em plano pelo custo estimado | `storage/queryoptimizer` | [página](docs/storage/90-query-optimizer.html) |
| 91 | Processamento de grafos: Pregel e PageRank | Processamento de dados | PageRank e componentes conexos num motor BSP | `dataprocessing/pregel` | [página](docs/dataprocessing/91-graph-processing.html) |
| 92 | Chaos engineering | Resiliência | Experimentos de caos com guarda que aborta sozinha | `resilience/chaos` | [página](docs/resilience/92-chaos-engineering.html) |
| 93 | API gateway e BFF | Tráfego | A porta de entrada das APIs, com BFF e agregação | `traffic/apigateway` | [página](docs/traffic/93-api-gateway.html) |
| 94 | Autorização: RBAC × ABAC × ReBAC (Zanzibar) | Tráfego | Permissões por papel, atributo e relação, no estilo Zanzibar | `traffic/authorization` | [página](docs/traffic/94-authorization-zanzibar.html) |
| 95 | SLOs, error budgets e alertas | Observabilidade | SLOs, error budget e alertas por burn rate | `observability/slo` | [página](docs/observability/95-slo-error-budgets.html) |
| 96 | Mapas e rotas (Dijkstra, A*, contraction hierarchies) | Estudos de caso | Rotas numa malha de 10.000 cruzamentos | `casestudies/routing` | [página](docs/casestudies/96-maps-routing.html) |
| 97 | Motor de busca de ponta a ponta | Estudos de caso | Um buscador de ponta a ponta numa web de 4.600 páginas | `casestudies/searchengine` | [página](docs/casestudies/97-search-engine.html) |
| 98 | Sistema de recomendação | Estudos de caso | Recomendações para 3.000 usuários e 1.200 itens | `casestudies/recommendation` | [página](docs/casestudies/98-recommendation-system.html) |
| 99 | Servidor de jogo multiplayer | Estudos de caso | Um jogo multiplayer numa rede simulada com semente fixa | `casestudies/gameserver` | [página](docs/casestudies/99-multiplayer-game-server.html) |
| 100 | Servindo LLMs: batching contínuo e KV cache | Estudos de caso | Um servidor de LLM com batching contínuo e KV cache paginado | `casestudies/llmserving` | [página](docs/casestudies/100-llm-serving.html) |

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
3. Crie `docs/<categoria>/NN-nome.html` (links para outras páginas com `../<categoria>/`, índice em `../index.html`) e adicione o item na lista de `docs/index.html`, com o grupo certo; o checador confere os contadores dos filtros.
4. Adicione a linha na tabela acima.
5. Rode `python3 scripts/check_docs.py --run` antes do commit.
