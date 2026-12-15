package systemdesign;

import systemdesign.caching.cachecluster.CacheClusterDemo;
import systemdesign.caching.invalidation.InvalidationDemo;
import systemdesign.caching.lru.LruCacheDemo;
import systemdesign.caching.tinylfu.TinyLfuDemo;
import systemdesign.casestudies.adclicks.AdClicksDemo;
import systemdesign.casestudies.autocomplete.AutocompleteDemo;
import systemdesign.casestudies.chat.ChatDemo;
import systemdesign.casestudies.collabedit.CollabEditDemo;
import systemdesign.casestudies.crawler.CrawlerDemo;
import systemdesign.casestudies.exchange.ExchangeDemo;
import systemdesign.casestudies.filesync.FileSyncDemo;
import systemdesign.casestudies.geosearch.GeoSearchDemo;
import systemdesign.casestudies.kvstore.KvStoreDemo;
import systemdesign.casestudies.leaderboard.LeaderboardDemo;
import systemdesign.casestudies.newsfeed.NewsFeedDemo;
import systemdesign.casestudies.notifications.NotificationsDemo;
import systemdesign.casestudies.payments.PaymentsDemo;
import systemdesign.casestudies.ridematching.RideMatchingDemo;
import systemdesign.casestudies.scheduler.SchedulerDemo;
import systemdesign.casestudies.ticketing.TicketingDemo;
import systemdesign.casestudies.urlshortener.UrlShortenerDemo;
import systemdesign.casestudies.videostreaming.VideoStreamingDemo;
import systemdesign.dataprocessing.cdc.CdcDemo;
import systemdesign.dataprocessing.columnar.ColumnarDemo;
import systemdesign.dataprocessing.lakehouse.LakehouseDemo;
import systemdesign.dataprocessing.mapreduce.MapReduceDemo;
import systemdesign.dataprocessing.streaming.StreamingDemo;
import systemdesign.messaging.deadletter.DeadLetterQueueDemo;
import systemdesign.messaging.eventsourcing.EventSourcingDemo;
import systemdesign.messaging.exactlyonce.ExactlyOnceDemo;
import systemdesign.messaging.partitionedlog.PartitionedLogDemo;
import systemdesign.messaging.pubsub.PubSubDemo;
import systemdesign.messaging.saga.SagaDemo;
import systemdesign.messaging.timingwheel.TimingWheelDemo;
import systemdesign.messaging.twophasecommit.TwoPhaseCommitDemo;
import systemdesign.observability.logs.LogsDemo;
import systemdesign.observability.metrics.MetricsDemo;
import systemdesign.observability.tracing.TracingDemo;
import systemdesign.partitioning.clocks.ClocksDemo;
import systemdesign.partitioning.consistency.ConsistencyDemo;
import systemdesign.partitioning.consistenthashing.ConsistentHashingDemo;
import systemdesign.partitioning.coordination.CoordinationDemo;
import systemdesign.partitioning.crdt.CrdtDemo;
import systemdesign.partitioning.distlock.DistributedLockDemo;
import systemdesign.partitioning.gossip.GossipDemo;
import systemdesign.partitioning.hashing.HashingDemo;
import systemdesign.partitioning.merkle.MerkleDemo;
import systemdesign.partitioning.multiregion.MultiRegionDemo;
import systemdesign.partitioning.paxos.PaxosDemo;
import systemdesign.partitioning.quorum.QuorumDemo;
import systemdesign.partitioning.raft.RaftDemo;
import systemdesign.partitioning.replication.ReplicationDemo;
import systemdesign.partitioning.sharding.ShardingDemo;
import systemdesign.ratelimiting.distributed.DistributedRateLimitDemo;
import systemdesign.ratelimiting.leakybucket.LeakyBucketDemo;
import systemdesign.ratelimiting.slidingwindow.SlidingWindowDemo;
import systemdesign.ratelimiting.tokenbucket.TokenBucketDemo;
import systemdesign.resilience.autoscaling.AutoscalingDemo;
import systemdesign.resilience.backpressure.BackpressureDemo;
import systemdesign.resilience.bulkhead.BulkheadDemo;
import systemdesign.resilience.circuitbreaker.CircuitBreakerDemo;
import systemdesign.resilience.multitenancy.MultiTenancyDemo;
import systemdesign.resilience.progressivedelivery.ProgressiveDeliveryDemo;
import systemdesign.resilience.retry.RetryDemo;
import systemdesign.storage.backup.BackupDemo;
import systemdesign.storage.bloomfilter.BloomFilterDemo;
import systemdesign.storage.btree.BTreeDemo;
import systemdesign.storage.erasurecoding.ErasureCodingDemo;
import systemdesign.storage.invertedindex.InvertedIndexDemo;
import systemdesign.storage.lsmtree.LsmTreeDemo;
import systemdesign.storage.mvcc.MvccDemo;
import systemdesign.storage.objectstorage.ObjectStorageDemo;
import systemdesign.storage.sketches.SketchesDemo;
import systemdesign.storage.vectorsearch.VectorSearchDemo;
import systemdesign.traffic.auth.AuthDemo;
import systemdesign.traffic.cdn.CdnDemo;
import systemdesign.traffic.connectionpool.ConnectionPoolDemo;
import systemdesign.traffic.discovery.DiscoveryDemo;
import systemdesign.traffic.loadbalancer.LoadBalancerDemo;
import systemdesign.traffic.taillatency.TailLatencyDemo;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Ponto de entrada único para todos os exemplos.
 *
 * <pre>
 *   Launcher            lista os exemplos
 *   Launcher 11         roda o exemplo pelo número
 *   Launcher raft       roda o exemplo pelo id
 * </pre>
 *
 * Cada demo continua tendo o seu próprio {@code main} e pode ser rodada direto pela IDE.
 * Para adicionar um exemplo novo: crie o pacote com a classe {@code XxxDemo} e registre uma linha em {@link #EXAMPLES}.
 */
public final class Launcher {

    @FunctionalInterface
    interface Demo {
        void run(String[] args) throws Exception;
    }

    record Example(String number, String id, String title, String doc, Demo demo) {
    }

    static final List<Example> EXAMPLES = List.of(
            new Example("01", "token-bucket", "Rate limiter: token bucket", "01-rate-limiter-token-bucket.html", TokenBucketDemo::main),
            new Example("02", "sliding-window", "Rate limiter: sliding window", "02-rate-limiter-sliding-window.html", SlidingWindowDemo::main),
            new Example("03", "leaky-bucket", "Rate limiter: leaky bucket", "03-rate-limiter-leaky-bucket.html", LeakyBucketDemo::main),
            new Example("04", "consistent-hashing", "Consistent hashing", "04-consistent-hashing.html", ConsistentHashingDemo::main),
            new Example("05", "load-balancer", "Load balancer", "05-load-balancer.html", LoadBalancerDemo::main),
            new Example("06", "circuit-breaker", "Circuit breaker", "06-circuit-breaker.html", CircuitBreakerDemo::main),
            new Example("07", "bulkhead", "Bulkhead", "07-bulkhead.html", BulkheadDemo::main),
            new Example("08", "retry", "Retry com backoff", "08-retry-backoff.html", RetryDemo::main),
            new Example("09", "lru-cache", "Cache LRU", "09-lru-cache.html", LruCacheDemo::main),
            new Example("10", "quorum", "Replicação com quórum", "10-quorum-replication.html", QuorumDemo::main),
            new Example("11", "raft", "Consenso com Raft", "11-raft-consensus.html", RaftDemo::main),
            new Example("12", "distributed-lock", "Lock distribuído", "12-distributed-lock.html", DistributedLockDemo::main),
            new Example("13", "dead-letter-queue", "Fila com dead-letter queue", "13-dead-letter-queue.html", DeadLetterQueueDemo::main),
            new Example("14", "exactly-once", "Exactly-once em mensageria", "14-exactly-once.html", ExactlyOnceDemo::main),
            new Example("15", "saga", "Saga", "15-saga.html", SagaDemo::main),
            new Example("16", "event-sourcing", "CQRS e event sourcing", "16-cqrs-event-sourcing.html", EventSourcingDemo::main),
            new Example("17", "bloom-filter", "Bloom filter", "17-bloom-filter.html", BloomFilterDemo::main),
            new Example("18", "lsm-tree", "LSM tree", "18-lsm-tree.html", LsmTreeDemo::main),
            new Example("19", "gossip", "Gossip e detecção de falhas", "19-gossip.html", GossipDemo::main),
            new Example("20", "two-phase-commit", "Two-phase commit", "20-two-phase-commit.html", TwoPhaseCommitDemo::main),
            new Example("21", "mvcc", "MVCC e níveis de isolamento", "21-mvcc-isolation.html", MvccDemo::main),
            new Example("22", "partitioned-log", "Log particionado e consumer groups", "22-partitioned-log.html", PartitionedLogDemo::main),
            new Example("23", "sketches", "HyperLogLog e Count-Min Sketch", "23-hyperloglog-count-min.html", SketchesDemo::main),
            new Example("24", "merkle", "Merkle tree e anti-entropy", "24-merkle-anti-entropy.html", MerkleDemo::main),
            new Example("25", "url-shortener", "Encurtador de URL", "25-url-shortener.html", UrlShortenerDemo::main),
            new Example("26", "crdt", "CRDTs", "26-crdts.html", CrdtDemo::main),
            new Example("27", "replication", "Replicação líder-seguidor", "27-leader-follower-replication.html", ReplicationDemo::main),
            new Example("28", "clocks", "Relógios lógicos (Lamport e HLC)", "28-logical-clocks.html", ClocksDemo::main),
            new Example("29", "sharding", "Sharding e resharding", "29-sharding.html", ShardingDemo::main),
            new Example("30", "btree", "B+tree", "30-btree.html", BTreeDemo::main),
            new Example("31", "timing-wheel", "Timing wheel", "31-timing-wheel.html", TimingWheelDemo::main),
            new Example("32", "backpressure", "Backpressure e load shedding", "32-backpressure-load-shedding.html", BackpressureDemo::main),
            new Example("33", "news-feed", "Feed de notícias", "33-news-feed.html", NewsFeedDemo::main),
            new Example("34", "chat", "Chat e presença online", "34-chat-presence.html", ChatDemo::main),
            new Example("35", "geosearch", "Busca por proximidade", "35-proximity-search.html", GeoSearchDemo::main),
            new Example("36", "leaderboard", "Leaderboard em tempo real", "36-leaderboard.html", LeaderboardDemo::main),
            new Example("37", "streaming", "Stream processing: janelas e watermarks", "37-stream-windows-watermarks.html", StreamingDemo::main),
            new Example("38", "cdc", "Change data capture (CDC)", "38-change-data-capture.html", CdcDemo::main),
            new Example("39", "inverted-index", "Índice invertido e busca full-text", "39-inverted-index.html", InvertedIndexDemo::main),
            new Example("40", "erasure-coding", "Erasure coding × replicação", "40-erasure-coding.html", ErasureCodingDemo::main),
            new Example("41", "payments", "Sistema de pagamentos", "41-payment-system.html", PaymentsDemo::main),
            new Example("42", "ticketing", "Reserva de ingressos", "42-ticket-booking.html", TicketingDemo::main),
            new Example("43", "mapreduce", "MapReduce e processamento em lote", "43-mapreduce.html", MapReduceDemo::main),
            new Example("44", "columnar", "Armazenamento colunar e compressão", "44-columnar-storage.html", ColumnarDemo::main),
            new Example("45", "cdn", "CDN e cache na borda", "45-cdn-edge-cache.html", CdnDemo::main),
            new Example("46", "discovery", "Service discovery e balanceamento global", "46-service-discovery.html", DiscoveryDemo::main),
            new Example("47", "paxos", "Paxos", "47-paxos.html", PaxosDemo::main),
            new Example("48", "coordination", "Serviço de coordenação (estilo ZooKeeper)", "48-coordination-service.html", CoordinationDemo::main),
            new Example("49", "autocomplete", "Autocomplete", "49-autocomplete.html", AutocompleteDemo::main),
            new Example("50", "scheduler", "Agendador distribuído de jobs", "50-distributed-scheduler.html", SchedulerDemo::main),
            new Example("51", "crawler", "Web crawler", "51-web-crawler.html", CrawlerDemo::main),
            new Example("52", "collabedit", "Edição colaborativa", "52-collaborative-editing.html", CollabEditDemo::main),
            new Example("53", "tail-latency", "Latência de cauda em escala", "53-tail-latency.html", TailLatencyDemo::main),
            new Example("54", "consistency", "Modelos de consistência na prática", "54-consistency-models.html", ConsistencyDemo::main),
            new Example("55", "metrics", "Métricas e séries temporais", "55-metrics-timeseries.html", MetricsDemo::main),
            new Example("56", "tracing", "Tracing distribuído", "56-distributed-tracing.html", TracingDemo::main),
            new Example("57", "progressive-delivery", "Canary, feature flags e deploy progressivo", "57-progressive-delivery.html", ProgressiveDeliveryDemo::main),
            new Example("58", "object-storage", "Object storage (estilo S3)", "58-object-storage.html", ObjectStorageDemo::main),
            new Example("59", "file-sync", "Sincronização de arquivos", "59-file-sync.html", FileSyncDemo::main),
            new Example("60", "exchange", "Motor de ordens de bolsa", "60-order-matching-engine.html", ExchangeDemo::main),
            new Example("61", "kv-store", "Key-value store estilo Dynamo", "61-dynamo-kv-store.html", KvStoreDemo::main),
            new Example("62", "multi-region", "Multi-região ativo-ativo", "62-multi-region.html", MultiRegionDemo::main),
            new Example("63", "multi-tenancy", "Multi-tenancy e isolamento", "63-multi-tenancy.html", MultiTenancyDemo::main),
            new Example("64", "vector-search", "Busca vetorial (HNSW)", "64-vector-search.html", VectorSearchDemo::main),
            new Example("65", "lakehouse", "Lakehouse e formato de tabela", "65-lakehouse-table-format.html", LakehouseDemo::main),
            new Example("66", "backup", "Backup e recuperação de desastres", "66-backup-disaster-recovery.html", BackupDemo::main),
            new Example("67", "auth", "Autenticação: sessão × JWT", "67-session-vs-jwt.html", AuthDemo::main),
            new Example("68", "notifications", "Sistema de notificações", "68-notification-system.html", NotificationsDemo::main),
            new Example("69", "connection-pool", "Connection pooling e head-of-line blocking", "69-connection-pooling.html", ConnectionPoolDemo::main),
            new Example("70", "autoscaling", "Autoscaling", "70-autoscaling.html", AutoscalingDemo::main),
            new Example("71", "rendezvous", "Rendezvous hashing e jump hash", "71-rendezvous-jump-hash.html", HashingDemo::main),
            new Example("72", "logs", "Pipeline de logs", "72-log-pipeline.html", LogsDemo::main),
            new Example("73", "ride-matching", "Matching de corridas", "73-ride-matching.html", RideMatchingDemo::main),
            new Example("74", "video-streaming", "Streaming de vídeo", "74-video-streaming.html", VideoStreamingDemo::main),
            new Example("75", "ad-clicks", "Agregação de cliques de anúncios", "75-ad-click-aggregation.html", AdClicksDemo::main),
            new Example("76", "tinylfu", "W-TinyLFU e admissão de cache", "76-tinylfu.html", TinyLfuDemo::main),
            new Example("77", "cache-invalidation", "Consistência e invalidação de cache", "77-cache-invalidation.html", InvalidationDemo::main),
            new Example("78", "cache-cluster", "Cluster de cache distribuído", "78-cache-cluster.html", CacheClusterDemo::main),
            new Example("79", "distributed-rate-limit", "Rate limiting distribuído entre gateways", "79-distributed-rate-limiting.html", DistributedRateLimitDemo::main),
            new Example("80", "pubsub", "Pub/sub com fan-out e filtros", "80-pubsub.html", PubSubDemo::main)
    );

    private Launcher() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            printList();
            return;
        }
        Optional<Example> found = find(args[0]);
        if (found.isEmpty()) {
            System.out.println("Exemplo não encontrado: " + args[0]);
            printList();
            System.exit(1);
        }
        Example e = found.get();
        System.out.printf("▶ %s %s  (diagrama: docs/%s)%n", e.number(), e.title(), e.doc());
        e.demo().run(Arrays.copyOfRange(args, 1, args.length));
    }

    static Optional<Example> find(String key) {
        String k = key.toLowerCase();
        return EXAMPLES.stream()
                .filter(e -> e.number().equals(k) || e.id().equals(k) || String.valueOf(Integer.parseInt(e.number())).equals(k))
                .findFirst();
    }

    private static void printList() {
        System.out.println("Uso: Launcher <número|id>\n");
        for (Example e : EXAMPLES) {
            System.out.printf("  %s  %-20s %s%n", e.number(), e.id(), e.title());
        }
    }
}
