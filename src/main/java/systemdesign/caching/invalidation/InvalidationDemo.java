package systemdesign.caching.invalidation;

import static systemdesign.common.Console.title;

import java.util.List;
import systemdesign.caching.invalidation.CacheModel.Config;
import systemdesign.caching.invalidation.CacheModel.Guard;
import systemdesign.caching.invalidation.CacheModel.Params;
import systemdesign.caching.invalidation.CacheModel.Result;
import systemdesign.caching.invalidation.CacheModel.WriteMode;

/**
 * Exemplo 77: consistência e invalidação de cache. O banco é a verdade; o cache é uma cópia que envelhece.
 * As corridas entre leitores e escritores decidem por quanto tempo a cópia mente.
 */
public final class InvalidationDemo {

    private InvalidationDemo() {
    }

    static final Config DELETE_AFTER = new Config("apaga depois de gravar", WriteMode.DELETE_AFTER, Guard.NONE, false);
    static final Config UPDATE = new Config("atualiza o cache", WriteMode.UPDATE_CACHE, Guard.NONE, false);
    static final Config DELETE_BEFORE = new Config("apaga antes de gravar", WriteMode.DELETE_BEFORE, Guard.NONE, false);
    static final Config DOUBLE = new Config("apaga duas vezes (+500 ms)", WriteMode.DOUBLE_DELETE, Guard.NONE, false);
    static final Config VERSIONED = new Config("apaga + set por versão", WriteMode.DELETE_AFTER, Guard.VERSION, false);
    static final Config LEASE = new Config("apaga + lease", WriteMode.DELETE_AFTER, Guard.LEASE, false);
    static final Config CDC = new Config("CDC apaga", WriteMode.DELETE_AFTER, Guard.NONE, true);
    static final Config CDC_VERSIONED = new Config("CDC apaga + set por versão", WriteMode.DELETE_AFTER, Guard.VERSION, true);

    public static void main(String[] args) {
        linhaDoTempo();
        estrategias();
        replica();
        ttl();
        quedaEntreCommitEDelete();
        manada();
        doisNiveis();
        leiaSuaEscrita();
    }

    static String pct(double x) {
        return String.format("%6.2f%%", 100 * x);
    }

    static String secs(double ms) {
        return ms < 1 ? "     0 s" : String.format("%6.1f s", ms / 1000);
    }

    // 1 -----------------------------------------------------------------------------------------
    static void linhaDoTempo() {
        title("1. A corrida clássica: o leitor atrasado grava o valor velho depois do delete");
        System.out.println("Preço do produto 42: v1 = R$ 100, v2 = R$ 80. O leitor R faz miss, lê v1 e pausa 150 ms;");
        System.out.println("nesse meio-tempo o escritor W grava v2 e apaga a chave. Depois, o leitor C lê em t=1000 ms.");
        for (Config c : List.of(DELETE_AFTER, LEASE, VERSIONED)) {
            Params p = new Params();
            p.keys = 1;
            CacheModel m = new CacheModel(c, p);
            m.logging = true;
            m.sim.at(0, () -> m.scriptedWrite(0, "setup", 0, 0));
            m.sim.at(5, () -> m.scriptedRead(0, "R", 2, 150));
            m.sim.at(20, () -> m.scriptedWrite(0, "W", 3, 1));
            m.sim.at(1000, () -> m.scriptedRead(0, "C", 2, 1));
            m.sim.run(2000);
            System.out.println();
            System.out.println("-- " + c.name() + " --");
            m.log.stream().skip(2).forEach(l -> System.out.println("  " + l));
        }
        System.out.println();
        System.out.println("Sem proteção, o cache fica com R$ 100 até o TTL (60 s) vencer, embora o banco diga R$ 80.");
    }

    // 2 -----------------------------------------------------------------------------------------
    static void estrategias() {
        title("2. Estratégias sob carga: 200 chaves Zipf, 2.000 leituras/s, 50 escritas/s, 2 min, 1% de pausas de 150 ms");
        System.out.printf("%-28s %8s %13s %13s %9s %10s %9s%n",
                "estratégia", "hit rate", "leituras >100", "chave×tempo", "episódios", "> 1 s", "pior");
        for (Config c : List.of(UPDATE, DELETE_BEFORE, DELETE_AFTER, DOUBLE, VERSIONED, LEASE)) {
            Result r = new CacheModel(c, new Params()).run();
            System.out.printf("%-28s %8s %6d (%s) %12s %9d %10d %9s%n", c.name(), pct(r.hitRate()),
                    r.staleReads, pct((double) r.staleReads / r.reads).trim(),
                    pct(r.staleKeyTimeMs / (200 * 120_000.0)), r.episodes, r.longEpisodes, secs(r.maxEpisodeMs));
        }
        System.out.println("leituras >100: leituras que devolveram uma versão substituída no banco há mais de 100 ms.");
        System.out.println("chave×tempo: fração do tempo, somada sobre as chaves, em que o cache mostrava valor velho.");
        System.out.println("episódio: período contínuo em que uma chave ficou velha no cache; 'pior' é o mais longo.");
    }

    // 2b ----------------------------------------------------------------------------------------
    static void replica() {
        title("2b. O miss lê de uma réplica 200 ms atrás do primário (mesma carga, escritas 5/s espalhadas)");
        System.out.printf("%-28s %8s %13s %9s %10s %9s %9s%n",
                "estratégia", "hit rate", "leituras >100", "episódios", "> 1 s", "pior", "recusados");
        for (Config c : List.of(DELETE_AFTER, DOUBLE, LEASE, VERSIONED)) {
            Params p = new Params();
            p.replicaLagMs = 200;
            p.writesPerSec = 5;
            p.zipfWrites = false;
            Result r = new CacheModel(c, p).run();
            System.out.printf("%-28s %8s %13d %9d %10d %9s %9d%n", c.name(), pct(r.hitRate()), r.staleReads,
                    r.episodes, r.longEpisodes, secs(r.maxEpisodeMs), r.setsRefused);
        }
        System.out.println("Logo depois do delete, a réplica ainda não tem a escrita: o próximo miss lê o valor velho e o põe no cache.");
        System.out.println("O lease não ajuda (ninguém apaga depois do set); o segundo delete, 500 ms depois, e a versão ajudam.");
    }

    // 3 -----------------------------------------------------------------------------------------
    static void ttl() {
        title("3. O TTL é a rede de segurança: limita quanto dura o erro, e cobra em hit rate");
        System.out.printf("%-10s %-24s %8s %11s %13s %9s%n", "TTL", "estratégia", "hit rate", "banco/s", "leituras >100", "pior");
        for (double ttl : new double[] {1_000, 5_000, 60_000, 600_000}) {
            for (Config c : List.of(DELETE_AFTER, VERSIONED)) {
                Params p = new Params();
                p.ttlMs = ttl;
                Result r = new CacheModel(c, p).run();
                System.out.printf("%-10s %-24s %8s %11.0f %13d %9s%n", secs(ttl).trim(), c.name(), pct(r.hitRate()),
                        r.dbReads / 120.0, r.staleReads, secs(r.maxEpisodeMs));
            }
        }
        System.out.println("Com a corrida corrigida (set por versão), o TTL pode ser longo: ele deixa de ser o que conserta o erro.");
    }

    // 4 -----------------------------------------------------------------------------------------
    static void quedaEntreCommitEDelete() {
        title("4. O processo cai entre o commit e o delete (1% das escritas): aplicação × CDC");
        System.out.printf("%-42s %10s %13s %10s %9s%n", "quem invalida", "perdidas", "leituras >100", "> 1 s", "pior");
        {
            for (Config c : List.of(DELETE_AFTER, VERSIONED)) {
                Params p = new Params();
                p.crashProb = 0.01;
                Result r = new CacheModel(c, p).run();
                System.out.printf("%-42s %10d %13d %10d %9s%n", "app: " + c.name(), r.lostInvalidations, r.staleReads,
                        r.longEpisodes, secs(r.maxEpisodeMs));
            }
        }
        for (double lag : new double[] {20, 100, 500}) {
            for (Config c : List.of(CDC, CDC_VERSIONED)) {
                Params p = new Params();
                p.crashProb = 0.01;
                p.cdcLagMeanMs = lag;
                Result r = new CacheModel(c, p).run();
                System.out.printf("%-42s %10d %13d %10d %9s%n", c.name() + " (atraso " + (long) lag + " ms)",
                        r.lostInvalidations, r.staleReads, r.longEpisodes, secs(r.maxEpisodeMs));
            }
        }
        System.out.println("O CDC lê o log do banco: nenhuma invalidação se perde, mas o atraso dele vira janela de leitura velha.");
    }

    // 5 -----------------------------------------------------------------------------------------
    static void manada() {
        title("5. Chave quente invalidada: 5.000 leituras/s nela, consulta de 20 ms, 2 escritas/s");
        System.out.printf("%-24s %14s %14s %13s %12s%n", "estratégia", "consultas/inv.", "banco na chave", "esperas lease", "leituras >100");
        for (Config c : List.of(DELETE_AFTER, VERSIONED, LEASE)) {
            Params p = new Params();
            p.keys = 1;
            p.readsPerSec = 5000;
            p.writesPerSec = 2;
            p.dbReadMeanMs = 20;
            p.durationMs = 60_000;
            Result r = new CacheModel(c, p).run();
            System.out.printf("%-24s %14.1f %14d %13d %12d%n", c.name(),
                    (double) r.hotDbReads / Math.max(1, r.hotInvalidations), r.hotDbReads, r.leaseWaits, r.staleReads);
        }
        System.out.println("O lease também limita a manada: só quem tem o lease vai ao banco; os outros esperam 10 ms e relêem o cache.");
    }

    // 6 -----------------------------------------------------------------------------------------
    static void doisNiveis() {
        title("6. Dois níveis: L1 em memória em 10 servidores sobre um L2 correto (4.000 leituras/s, 50 escritas/s)");
        System.out.printf("%-34s %9s %13s %9s %12s%n", "L1", "hit L1", "leituras >100", "pior", "mensagens");
        Object[][] cases = {
                {"sem L1 (só L2)", 0.0, false, 0.0},
                {"TTL 30 s, sem aviso", 30_000.0, false, 0.0},
                {"TTL 5 s, sem aviso", 5_000.0, false, 0.0},
                {"TTL 30 s + pub/sub", 30_000.0, true, 0.0},
                {"TTL 30 s + pub/sub, 1% perdidas", 30_000.0, true, 0.01},
                {"TTL 5 s + pub/sub, 1% perdidas", 5_000.0, true, 0.01},
        };
        for (Object[] c : cases) {
            Tiered.Params p = new Tiered.Params();
            p.l1TtlMs = (double) c[1];
            p.pubsub = (boolean) c[2];
            p.lossProb = (double) c[3];
            Tiered.Result r = Tiered.run(p);
            System.out.printf("%-34s %9s %13d %9s %12d%n", c[0], pct(r.l1HitRate()), r.staleReads(), secs(r.maxStaleMs()), r.messages());
        }
        System.out.println("O L1 multiplica as cópias: cada servidor precisa saber da escrita. Pub/sub é rápido mas não é garantido.");
    }

    // 7 -----------------------------------------------------------------------------------------
    static void leiaSuaEscrita() {
        title("7. Leia a sua escrita: o usuário salva e recarrega a página 1 ms depois da confirmação");
        System.out.printf("%-44s %10s %12s %16s%n", "quando a escrita confirma", "escritas", "viu o velho", "latência média");
        for (double async : new double[] {50, 0}) {
            Params p = new Params();
            p.asyncDeleteMeanMs = async;
            p.slowProb = 0;
            CacheModel m = new CacheModel(DELETE_AFTER, p);
            long[] st = new long[3]; // escritas, viu o velho, soma latência ×1000
            Runnable[] user = new Runnable[1];
            user[0] = () -> {
                int k = m.pickKey();
                // Garante que a chave está no cache antes, como numa página já aberta.
                m.read(k, v0 -> {
                    double t0 = m.sim.now;
                    m.write(k, own -> {
                        st[0]++;
                        st[2] += (long) ((m.sim.now - t0) * 1000);
                        m.sim.after(1, () -> m.read(k, seen -> {
                            if (seen < own) st[1]++;
                        }));
                    });
                });
                if (m.sim.now < 60_000) m.sim.after(m.sim.exp(20), user[0]);
            };
            m.sim.after(0, user[0]);
            m.sim.run(61_000);
            String name = async > 0 ? "no commit; delete vai por fila (~50 ms)" : "depois do delete no cache";
            System.out.printf("%-44s %10d %12s %13.1f ms%n", name, st[0], pct((double) st[1] / st[0]), st[2] / 1000.0 / st[0]);
        }
        System.out.println("Invalidar de forma assíncrona é mais rápido para quem grava, mas o próprio autor pode ver o valor antigo.");
    }
}
