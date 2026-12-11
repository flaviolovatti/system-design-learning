package systemdesign.casestudies.newsfeed;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Serviço de feed com três estratégias de fan-out.
 *
 *  - PUSH (fan-out na escrita): ao publicar, o id do post é gravado na timeline em cache de cada seguidor.
 *    Ler o feed é ler UMA lista pronta. Publicar custa uma escrita por seguidor: barato para a maioria,
 *    caríssimo para quem tem milhões.
 *  - PULL (fan-out na leitura): publicar é uma escrita só. Ler o feed é buscar os posts recentes de cada
 *    conta que eu sigo e juntar (merge) na hora: uma busca por conta seguida.
 *  - HYBRID: push para autores comuns e pull só para as "celebridades" (seguidores >= limiar). O feed é a
 *    timeline pronta + os posts recentes das poucas celebridades que eu sigo.
 *
 * A timeline guarda só ids (não o conteúdo) e só os {@code timelineCap} mais recentes. Se a página pedida é
 * mais antiga que o que está guardado, o resto vem por pull (fallback).
 * Com {@code skipInactive}, o push pula quem não abre o app; quando essa pessoa volta, a timeline é
 * reconstruída por pull uma vez.
 *
 * Os custos são contados em operações de armazenamento ("buscas"), não medidos em tempo.
 */
final class FeedService {

    enum Strategy { PUSH, PULL, HYBRID }

    final Strategy strategy;
    private final SocialGraph g;
    private Posts posts;
    private final int celebrityThreshold;
    private final int timelineCap;
    private final boolean skipInactive;
    final boolean[] active;
    private final Timeline[] timelines;

    long timelineWrites, rebuilds, rebuildFetches, fallbacks;
    final IntStats fetchesPerRead = new IntStats();
    final IntStats writesPerPost = new IntStats();

    FeedService(Strategy s, SocialGraph g, Posts posts, int celebrityThreshold, int timelineCap, boolean skipInactive, boolean[] active) {
        this.strategy = s;
        this.g = g;
        this.posts = posts;
        this.celebrityThreshold = s == Strategy.HYBRID ? celebrityThreshold : Integer.MAX_VALUE;
        this.timelineCap = timelineCap;
        this.skipInactive = skipInactive;
        this.active = active.clone();
        this.timelines = new Timeline[g.users];
    }

    /** Liga o serviço a uma tabela de posts (compartilhada quando vários serviços rodam a mesma carga). */
    void attach(Posts p) {
        this.posts = p;
    }

    boolean isCelebrity(int user) {
        return g.followers[user].length >= celebrityThreshold;
    }

    /** O post {@code id} de {@code author} acabou de ser gravado em {@link Posts}. */
    void onPost(int author, int id) {
        if (strategy == Strategy.PULL || isCelebrity(author)) {
            writesPerPost.add(0);
            return;
        }
        int writes = 0;
        for (int f : g.followers[author]) {
            if (skipInactive && !active[f]) continue;          // ninguém vai ler: não grava
            timeline(f).push(id);
            writes++;
        }
        timelineWrites += writes;
        writesPerPost.add(writes);
    }

    /** Os {@code limit} posts mais novos com id < {@code cursor}, do mais novo para o mais antigo. */
    int[] read(int user, int limit, int cursor) {
        if (strategy == Strategy.PULL) {
            int[] r = pull(user, limit, cursor, false, Integer.MAX_VALUE);
            fetchesPerRead.add(g.followees[user].length);
            return r;
        }
        int fetches = 0;
        if (skipInactive && !active[user]) {                    // voltou depois de sumir: reconstrói por pull
            rebuild(user);
            fetches += g.followees[user].length;
        }
        Timeline tl = timeline(user);
        fetches++;                                              // ler a timeline pronta
        List<Integer> out = new ArrayList<>(tl.page(limit, cursor));
        int celebFetches = 0;
        for (int v : g.followees[user]) {
            if (isCelebrity(v)) {                               // híbrido: celebridades vêm por pull
                celebFetches++;
                posts.latestOf(v, limit, cursor, out);
            }
        }
        fetches += celebFetches;
        if (tl.boundary > 0 && countAtLeast(out, tl.boundary, cursor) < limit) {
            // a página passou do mais antigo guardado: busca o resto por pull
            fallbacks++;
            int below = Math.min(cursor, tl.boundary);
            out.addAll(toList(pull(user, limit, below, true, celebrityThreshold)));
            fetches += g.followees[user].length - celebFetches;
        }
        fetchesPerRead.add(fetches);
        return topDistinct(out, limit);
    }

    private void rebuild(int user) {
        rebuilds++;
        rebuildFetches += g.followees[user].length;
        int[] latest = pull(user, timelineCap, Integer.MAX_VALUE, true, celebrityThreshold);
        Timeline tl = new Timeline(timelineCap);
        for (int i = latest.length - 1; i >= 0; i--) tl.push(latest[i]);
        tl.boundary = latest.length == timelineCap ? latest[latest.length - 1] : 0;
        timelines[user] = tl;
        active[user] = true;
    }

    /** Fan-out na leitura: os mais novos de cada conta seguida (opcionalmente sem as celebridades). */
    private int[] pull(int user, int limit, int cursor, boolean skipCelebs, int threshold) {
        List<Integer> cand = new ArrayList<>();
        for (int v : g.followees[user]) {
            if (skipCelebs && g.followers[v].length >= threshold) continue;
            posts.latestOf(v, limit, cursor, cand);
        }
        return topDistinct(cand, limit);
    }

    private Timeline timeline(int u) {
        if (timelines[u] == null) timelines[u] = new Timeline(timelineCap);
        return timelines[u];
    }

    long timelineEntries() {
        long e = 0;
        for (Timeline t : timelines) if (t != null) e += t.size;
        return e;
    }

    private static int countAtLeast(List<Integer> ids, int boundary, int cursor) {
        int c = 0;
        for (int id : ids) if (id >= boundary && id < cursor) c++;
        return c;
    }

    static int[] topDistinct(List<Integer> ids, int limit) {
        int[] a = ids.stream().mapToInt(Integer::intValue).toArray();
        Arrays.sort(a);
        int[] out = new int[Math.min(limit, a.length)];
        int n = 0;
        for (int i = a.length - 1; i >= 0 && n < out.length; i--) {
            if (n > 0 && out[n - 1] == a[i]) continue;
            out[n++] = a[i];
        }
        return Arrays.copyOf(out, n);
    }

    private static List<Integer> toList(int[] a) {
        List<Integer> l = new ArrayList<>(a.length);
        for (int x : a) l.add(x);
        return l;
    }

    // ---------------------------------------------------------------------------------------

    /** Timeline em cache: anel com os {@code cap} ids mais recentes. {@code boundary} = id mais antigo ainda garantido. */
    static final class Timeline {
        private final int[] ring;
        int size, head;
        int boundary;            // 0 = completa desde o início; > 0 = ids menores que isso podem ter sido descartados

        Timeline(int cap) {
            ring = new int[cap];
        }

        void push(int id) {
            if (size == ring.length) boundary = ring[(head) % ring.length] + 1;   // vai descartar o mais antigo
            ring[head] = id;
            head = (head + 1) % ring.length;
            if (size < ring.length) size++;
        }

        List<Integer> page(int limit, int cursor) {
            List<Integer> out = new ArrayList<>();
            for (int i = 0; i < size && out.size() < limit; i++) {
                int id = ring[((head - 1 - i) % ring.length + ring.length) % ring.length];
                if (id < cursor) out.add(id);
            }
            return out;
        }
    }

    /** Coleta de valores para média e percentis. */
    static final class IntStats {
        private int[] v = new int[1024];
        private int n;

        void add(int x) {
            if (n == v.length) v = Arrays.copyOf(v, n * 2);
            v[n++] = x;
        }

        int count() {
            return n;
        }

        double mean() {
            long s = 0;
            for (int i = 0; i < n; i++) s += v[i];
            return n == 0 ? 0 : (double) s / n;
        }

        int percentile(double p) {
            int[] c = Arrays.copyOf(v, n);
            Arrays.sort(c);
            return n == 0 ? 0 : c[Math.min(n - 1, (int) Math.ceil(p * n) - 1)];
        }

        int max() {
            return percentile(1.0);
        }

        long sum() {
            long s = 0;
            for (int i = 0; i < n; i++) s += v[i];
            return s;
        }

        int[] values() {
            return Arrays.copyOf(v, n);
        }
    }
}
