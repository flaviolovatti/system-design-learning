package systemdesign.casestudies.llmserving;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/** Cargas sintéticas com semente fixa: chegadas Poisson, tamanhos com cauda longa (log-normal). */
final class Workload {

    private Workload() {
    }

    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Hash encadeado por bloco cheio: dois prompts só compartilham o bloco i se os tokens 0..fim do bloco i forem iguais. */
    static long[] keys(int[] pieces, int[] lens, int bs) {
        int total = 0;
        for (int l : lens) total += l;
        long[] k = new long[total / bs];
        long h = 0x9E3779B97F4A7C15L;
        int pos = 0;
        for (int p = 0; p < pieces.length; p++)
            for (int off = 0; off < lens[p]; off++) {
                h = mix(h ^ (((long) pieces[p] << 24) | off));
                pos++;
                if (pos % bs == 0 && pos / bs <= k.length) k[pos / bs - 1] = h;
            }
        return k;
    }

    static int logn(Random r, double median, double sigma, int lo, int hi) {
        return (int) Math.max(lo, Math.min(hi, Math.round(median * Math.exp(sigma * r.nextGaussian()))));
    }

    private static final int BS = 16;

    /** Chat avulso: prompt ~500 tokens, saída ~180 (medianas), cada prompt com conteúdo próprio. */
    static List<Req> chat(long seed, double ratePerS, double durS) {
        Random rnd = new Random(seed);
        List<Req> out = new ArrayList<>();
        double t = 0;
        int id = 0;
        while (true) {
            t += -Math.log(1 - rnd.nextDouble()) / ratePerS * 1000;
            if (t > durS * 1000) break;
            int p = logn(rnd, 500, 0.9, 16, 3000);
            int o = logn(rnd, 180, 0.9, 8, 1000);
            out.add(new Req(id, t, p, o, keys(new int[] {1_000_000 + id}, new int[] {p}, BS), false, -1));
            id++;
        }
        return out;
    }

    /** Chat avulso + um prompt longo (documento de 16.000 tokens, resposta de 100) a cada {@code everyS} segundos. */
    static List<Req> withLong(long seed, double ratePerS, double durS, double everyS) {
        List<Req> base = chat(seed, ratePerS, durS);
        List<Req> out = new ArrayList<>(base);
        int id = 500_000;
        for (double t = everyS * 1000 / 2; t < durS * 1000; t += everyS * 1000) {
            out.add(new Req(id, t, 16_000, 100, keys(new int[] {2_000_000 + id}, new int[] {16_000}, BS), true, -1));
            id++;
        }
        out.sort(Comparator.comparingDouble((Req r) -> r.arrival).thenComparingInt(r -> r.id));
        return out;
    }

    static final int[] SYS_LEN = {1500, 900, 2400};

    /**
     * Conversas com várias voltas: cada prompt = system prompt (um de 3) + histórico + mensagem nova.
     * A volta k chega 15 s + exp(15 s) depois da anterior, sem esperar a resposta (premissa).
     */
    static List<Req> conversations(long seed, double convPerS, double durS) {
        Random rnd = new Random(seed);
        List<Req> out = new ArrayList<>();
        double start = 0;
        int id = 0, conv = 0, piece = 10;
        while (true) {
            start += -Math.log(1 - rnd.nextDouble()) / convPerS * 1000;
            if (start > durS * 1000) break;
            double u = rnd.nextDouble();
            int sys = u < 0.5 ? 0 : u < 0.8 ? 1 : 2;
            int turns = 1;
            while (turns < 8 && rnd.nextDouble() < 0.7) turns++;
            List<Integer> ids = new ArrayList<>(List.of(sys + 1));
            List<Integer> lens = new ArrayList<>(List.of(SYS_LEN[sys]));
            double t = start;
            for (int k = 0; k < turns; k++) {
                int um = logn(rnd, 60, 0.7, 5, 400);
                int ans = logn(rnd, 200, 0.7, 10, 800);
                ids.add(piece++);
                lens.add(um);
                int prompt = lens.stream().mapToInt(Integer::intValue).sum();
                if (prompt + ans > 8000) break;
                int[] pi = ids.stream().mapToInt(Integer::intValue).toArray();
                int[] li = lens.stream().mapToInt(Integer::intValue).toArray();
                out.add(new Req(id++, t, prompt, ans, keys(pi, li, BS), false, conv));
                ids.add(piece++);
                lens.add(ans);
                t += 15_000 - Math.log(1 - rnd.nextDouble()) * 15_000;
            }
            conv++;
        }
        out.sort(Comparator.comparingDouble((Req r) -> r.arrival).thenComparingInt(r -> r.id));
        return out;
    }
}
