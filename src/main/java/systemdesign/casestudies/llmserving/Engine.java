package systemdesign.casestudies.llmserving;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Consumer;

/**
 * Uma réplica (uma GPU) servindo um LLM, simulada passo a passo com relógio próprio.
 *
 * <p>Cada passo processa um lote: um token para cada sequência que está gerando (decode) e uma parte do prompt das que
 * estão entrando (prefill). O agendador decide quem entra no lote; o alocador de KV decide se cabe.
 */
final class Engine {

    enum Batching { STATIC, DYNAMIC, CONTINUOUS }
    enum Preempt { RECOMPUTE, SWAP }
    enum Role { BOTH, PREFILL, DECODE }

    static final class Cfg {
        Batching batching = Batching.CONTINUOUS;
        int batchSize = 32;           // estático/dinâmico
        double windowMs = 50;         // dinâmico: espera até juntar o lote
        double staticTimeoutMs = 1000;
        int maxSeqs = 64;             // contínuo
        int kvBlocks = 4096;          // 4096 × 16 tokens × 128 KiB = 8 GiB de KV
        int blockSize = 16;
        boolean contiguous;           // reserva max_len por sequência
        int maxLen = 4096;
        Preempt preempt = Preempt.RECOMPUTE;
        boolean prefixCache;
        int chunk;                    // 0 = prefill inteiro num passo; >0 = orçamento de tokens por passo
        Role role = Role.BOTH;
        Consumer<Req> handoff;        // PREFILL: para onde vai a sequência depois do prefill

        Cfg copy() {
            Cfg c = new Cfg();
            c.batching = batching; c.batchSize = batchSize; c.windowMs = windowMs; c.staticTimeoutMs = staticTimeoutMs;
            c.maxSeqs = maxSeqs; c.kvBlocks = kvBlocks; c.blockSize = blockSize; c.contiguous = contiguous;
            c.maxLen = maxLen; c.preempt = preempt; c.prefixCache = prefixCache; c.chunk = chunk; c.role = role;
            c.handoff = handoff;
            return c;
        }
    }

    final Cfg cfg;
    double clock;
    final PriorityQueue<Req> pending = new PriorityQueue<>((a, b) -> a.ready != b.ready ? Double.compare(a.ready, b.ready) : Integer.compare(a.id, b.id));
    final ArrayDeque<Req> waiting = new ArrayDeque<>();
    final ArrayDeque<Req> swapped = new ArrayDeque<>();
    final List<Req> running = new ArrayList<>();
    final List<Req> finished = new ArrayList<>();

    // KV: blocos próprios das sequências + blocos do prefix cache (LRU por acesso)
    int privUsed;
    int pinned;
    final LinkedHashMap<Long, int[]> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final int watermark;

    // estatísticas
    final DoubleList itl = new DoubleList();
    final DoubleList itlShort = new DoubleList();
    double busyMs, computeMsSum, occMs, kvAllocTokMs, kvUsedTokMs;
    long steps, preemptions, recomputeTokens, swapBytes, prefillComputed, promptTokens, cachedTokens, outTokens;
    double stallMs;

    Engine(Cfg cfg) {
        this.cfg = cfg;
        this.watermark = (int) Math.ceil(cfg.kvBlocks * 0.01);
    }

    int load() {
        return pending.size() + waiting.size() + swapped.size() + running.size();
    }

    void submit(Req r) {
        pending.add(r);
    }

    // ------------------------------------------------------------------ laço principal

    void advanceTo(double t) {
        while (true) {
            while (!pending.isEmpty() && pending.peek().ready <= clock) waiting.add(pending.poll());
            schedule();
            if (running.isEmpty()) {
                double next = Double.POSITIVE_INFINITY;
                if (!pending.isEmpty()) next = pending.peek().ready;
                if (!waiting.isEmpty()) {
                    double first = waiting.peekFirst().ready;
                    if (cfg.batching == Batching.DYNAMIC) next = Math.min(next, first + cfg.windowMs);
                    if (cfg.batching == Batching.STATIC) next = Math.min(next, first + cfg.staticTimeoutMs);
                }
                if (next == Double.POSITIVE_INFINITY || next > t) {
                    if (t != Double.POSITIVE_INFINITY) clock = Math.max(clock, t);
                    return;
                }
                clock = Math.max(clock, next);
                continue;
            }
            if (clock >= t) return;
            step();
        }
    }

    // ------------------------------------------------------------------ agendador

    private void schedule() {
        if (cfg.batching != Batching.CONTINUOUS) {
            if (!running.isEmpty() || waiting.isEmpty()) return;
            double first = waiting.peekFirst().ready;
            boolean ready = waiting.size() >= cfg.batchSize
                    || (cfg.batching == Batching.DYNAMIC && clock >= first + cfg.windowMs)
                    || (cfg.batching == Batching.STATIC && clock >= first + cfg.staticTimeoutMs);
            if (!ready) return;
            while (!waiting.isEmpty() && running.size() < cfg.batchSize && tryAdmit(waiting.peekFirst())) running.add(waiting.pollFirst());
            return;
        }
        while (!swapped.isEmpty() && running.size() < cfg.maxSeqs && trySwapIn(swapped.peekFirst())) running.add(swapped.pollFirst());
        if (!swapped.isEmpty()) return; // quem foi para a CPU volta antes de entrar gente nova
        while (!waiting.isEmpty() && running.size() < cfg.maxSeqs && tryAdmit(waiting.peekFirst())) running.add(waiting.pollFirst());
    }

    private int free() {
        return cfg.kvBlocks - privUsed - pinned;
    }

    private static int ceilDiv(int a, int b) {
        return (a + b - 1) / b;
    }

    private boolean tryAdmit(Req r) {
        int bs = cfg.blockSize;
        if (cfg.contiguous) {
            int need = cfg.maxLen / bs;
            if (free() < need) return false;
            allocate(need);
            r.priv = need;
            admitted(r, 0);
            return true;
        }
        int matched = 0;
        if (cfg.prefixCache && r.ctx == 0) {
            int limit = Math.min(r.keys.length, (r.target - 1) / bs);
            while (matched < limit && cache.containsKey(r.keys[matched])) matched++;
        }
        int need = ceilDiv(Math.max(r.target, r.ctx + 1), bs) - matched;
        // blocos casados que estão livres no cache deixam de contar como livres quando passam a ser usados
        int unpinnedMatched = 0;
        for (int i = 0; i < matched; i++) if (cache.get(r.keys[i])[0] == 0) unpinnedMatched++;
        if (free() - unpinnedMatched - need < watermark) return false;
        for (int i = 0; i < matched; i++) {
            int[] ref = cache.get(r.keys[i]);
            if (ref[0]++ == 0) pinned++;
        }
        allocate(need);
        r.shared = matched;
        r.priv = need;
        admitted(r, matched * bs);
        return true;
    }

    private void admitted(Req r, int reused) {
        if (r.ctx == 0) {
            r.prefilled = reused;
            r.ctx = reused;
        }
        if (!r.admittedOnce) {
            r.admittedOnce = true;
            r.cachedTokens = reused;
            promptTokens += r.prompt;
            cachedTokens += Math.min(reused, r.prompt);
        }
    }

    private void allocate(int n) {
        privUsed += n;
        while (privUsed + cache.size() > cfg.kvBlocks) evictOne();
    }

    private void evictOne() {
        Iterator<Map.Entry<Long, int[]>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue()[0] == 0) {
                it.remove();
                return;
            }
        }
        throw new IllegalStateException("KV sem bloco para despejar");
    }

    private void releaseShared(Req r) {
        for (int i = 0; i < r.shared; i++) {
            int[] ref = cache.get(r.keys[i]);
            if (--ref[0] == 0) pinned--;
        }
        r.shared = 0;
    }

    private void release(Req r, boolean keepPrompt) {
        int full = Math.min(r.keys.length, Math.min(r.ctx, r.prompt) / cfg.blockSize);
        int shared = r.shared;
        releaseShared(r);
        privUsed -= r.priv;
        r.priv = 0;
        if (keepPrompt && cfg.prefixCache) {
            for (int i = shared; i < full; i++) if (!cache.containsKey(r.keys[i])) cache.put(r.keys[i], new int[] {0});
            while (privUsed + cache.size() > cfg.kvBlocks) evictOne();
        }
    }

    private boolean trySwapIn(Req r) {
        int need = ceilDiv(r.ctx + 1, cfg.blockSize);
        if (free() - need < watermark) return false;
        allocate(need);
        r.priv = need;
        long bytes = (long) r.ctx * Model.KV_BYTES_PER_TOKEN;
        swapBytes += bytes;
        stallMs += bytes / Model.PCIE_BYTES_PER_MS;
        return true;
    }

    private void preempt(Req v) {
        running.remove(v);
        preemptions++;
        v.preemptions++;
        if (cfg.preempt == Preempt.SWAP) {
            long bytes = (long) v.ctx * Model.KV_BYTES_PER_TOKEN;
            swapBytes += bytes;
            stallMs += bytes / Model.PCIE_BYTES_PER_MS;
            releaseShared(v);
            privUsed -= v.priv;
            v.priv = 0;
            swapped.addLast(v);
        } else {
            release(v, false);
            v.ctx = 0;
            v.prefilled = 0;
            v.target = v.prompt + v.generated;
            recomputeTokens += v.target;
            waiting.addFirst(v);
        }
    }

    // ------------------------------------------------------------------ passo da GPU

    private void step() {
        int bs = cfg.blockSize;
        // 1. sequências em decode que vão cruzar a fronteira de um bloco precisam de um bloco novo
        if (!cfg.contiguous) {
            for (int i = 0; i < running.size(); i++) {
                Req r = running.get(i);
                if (!r.decoding()) continue;
                int need = ceilDiv(r.ctx + 1, bs) - r.shared - r.priv;
                while (need > 0 && free() < need) {
                    Req victim = running.get(running.size() - 1);
                    preempt(victim);
                    if (victim == r) break;
                }
                if (!running.contains(r)) { i--; continue; }
                if (need > 0) { allocate(need); r.priv += need; }
            }
        }
        if (running.isEmpty()) return;

        // 2. monta o lote
        int decode = 0;
        long kvRead = 0;
        for (Req r : running) if (r.decoding()) { decode++; kvRead += r.ctx; }
        int budget = cfg.chunk > 0 ? Math.max(0, cfg.chunk - decode) : Integer.MAX_VALUE;
        int[] take = new int[running.size()];
        long prefillTok = 0;
        for (int i = 0; i < running.size(); i++) {
            Req r = running.get(i);
            if (r.decoding() || budget <= 0) continue;
            int t = Math.min(r.target - r.prefilled, budget);
            take[i] = t;
            budget -= cfg.chunk > 0 ? t : 0;
            prefillTok += t;
            kvRead += r.prefilled;
        }
        double dt = Model.stepMs(decode + prefillTok, kvRead) + stallMs;
        long allocTok = (long) (privUsed + pinned) * bs;
        long usedTok = 0;
        for (Req r : running) usedTok += r.ctx;
        stallMs = 0;
        clock += dt;
        steps++;
        busyMs += dt;
        computeMsSum += Model.computeMs(decode + prefillTok);
        occMs += running.size() * dt;
        kvAllocTokMs += allocTok * dt;
        kvUsedTokMs += usedTok * dt;
        prefillComputed += prefillTok;

        // 3. aplica o resultado do passo
        List<Req> toRemove = new ArrayList<>();
        for (int i = 0; i < running.size(); i++) {
            Req r = running.get(i);
            if (r.decoding()) {
                r.ctx++;
                emit(r);
            } else if (take[i] > 0) {
                r.prefilled += take[i];
                r.ctx += take[i];
                if (r.decoding()) emit(r);
            }
            if (r.generated >= r.out) {
                r.done = clock;
                toRemove.add(r);
            } else if (cfg.role == Role.PREFILL && r.decoding()) {
                toRemove.add(r);
            }
        }
        for (Req r : toRemove) {
            running.remove(r);
            if (r.done >= 0) {
                release(r, true);
                finished.add(r);
            } else {
                release(r, false);
                r.ready = clock + r.ctx * Model.KV_BYTES_PER_TOKEN / Model.NET_BYTES_PER_MS;
                cfg.handoff.accept(r);
            }
        }
    }

    private void emit(Req r) {
        r.generated++;
        outTokens++;
        if (r.firstTok < 0) {
            r.firstTok = clock;
        } else {
            double gap = clock - r.lastTok;
            itl.add(gap);
            if (!r.longPrompt) itlShort.add(gap);
        }
        r.lastTok = clock;
    }

    /** Lista simples de doubles, sem caixa. */
    static final class DoubleList {
        double[] a = new double[1024];
        int n;

        void add(double v) {
            if (n == a.length) a = java.util.Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }

        double[] sorted() {
            double[] c = java.util.Arrays.copyOf(a, n);
            java.util.Arrays.sort(c);
            return c;
        }
    }
}
