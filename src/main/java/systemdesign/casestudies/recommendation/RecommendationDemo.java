package systemdesign.casestudies.recommendation;

import static systemdesign.common.Console.title;

import java.util.Locale;
import java.util.Random;

/**
 * Exemplo 98 — sistema de recomendação.
 *
 * <p>Seis cenários sobre o mesmo mundo sintético (semente 98, ver {@link World}): o funil de candidatos e
 * ranking, métricas offline × online e vazamento na divisão, cold start, o loop de feedback, frescor e
 * training-serving skew, e servir em escala com ANN. Tudo é contado ou vem das probabilidades declaradas, e a
 * saída é a mesma em toda execução.
 */
public final class RecommendationDemo {

    static final long SEED = 98;
    static final int EVAL = 1000;

    public static void main(String[] args) {
        World w = new World(SEED);
        Models.Split s = Models.Split.temporal(w);
        Funnel f = new Funnel(w, s, SEED + 1);
        int[] eval = evalUsers(s);
        int[] val = new int[300];
        for (int u = 2000, n = 0; n < 300; u++) if (s.test[u].length > 0) val[n++] = u;
        funnel(w, f, eval, val);
        offlineOnline(w, f, eval);
        coldStart(w, f, eval);
        feedbackLoop(w, eval);
        freshness(w, f, eval);
        serving(w, f, eval);
    }

    static int[] evalUsers(Models.Split s) {
        int[] out = new int[EVAL];
        int n = 0;
        for (int u = 0; u < World.U && n < EVAL; u++) if (s.test[u].length > 0) out[n++] = u;
        return out;
    }

    // ------------------------------------------------------------------ 1
    static void funnel(World w, Funnel f, int[] eval, int[] val) {
        title("1. O funil: quatro geradores de candidatos → ranker → regras");
        double vnd = f.fit(val);
        System.out.printf("Mundo: %d usuários, %d itens em %d tópicos, %d eventos em %d dias; treino nos dias 0–%d, teste nos dias %d–%d.%n",
                World.U, World.I, World.T, World.U * World.EVENTS, World.DAYS, World.SPLIT_DAY - 1, World.SPLIT_DAY, World.DAYS - 1);
        System.out.printf("Avaliação: %d usuários com itens novos no teste; cada gerador devolve %d candidatos.%n", eval.length, Funnel.CAND);
        System.out.printf("Ranker linear: pesos por busca em grade em %d outros usuários (NDCG@10 %s na validação): %s.%n%n",
                val.length, num(vnd, 3), weights(f));
        double[] rec100 = new double[4], rec10 = new double[4], nd10 = new double[4];
        double unionRec = 0, unionSize = 0, rRec10 = 0, rNd10 = 0, dNd10 = 0, topicsR = 0, topicsD = 0, ctrR = 0, ctrD = 0;
        for (int u : eval) {
            int[] te = f.s.test[u];
            Funnel.Cands c = f.candidates(u, f.s.train[u]);
            for (int g = 0; g < 4; g++) {
                rec100[g] += Models.recall(c.perGen[g], te);
                int[] t10 = Funnel.head(c.perGen[g], 10);
                rec10[g] += Models.recall(t10, te);
                nd10[g] += Models.ndcg(t10, te, 10);
            }
            unionRec += Models.recall(c.items, te);
            unionSize += c.items.length;
            int[] r = f.rank(c, false);
            int[] r10 = Funnel.head(r, 10), d10 = f.diversify(r, 3, 10);
            rRec10 += Models.recall(r10, te); rNd10 += Models.ndcg(r10, te, 10); dNd10 += Models.ndcg(d10, te, 10);
            topicsR += distinctTopics(w, r10); topicsD += distinctTopics(w, d10);
            ctrR += ctr(w, u, r10); ctrD += ctr(w, u, d10);
        }
        int n = eval.length;
        System.out.println("gerador               recall@100   recall@10   NDCG@10");
        for (int g = 0; g < 4; g++) System.out.printf("%-20s %10s %11s %9s%n", Funnel.GEN[g], pct(rec100[g] / n), pct(rec10[g] / n), num(nd10[g] / n, 3));
        System.out.printf("%-20s %10s   (%.0f candidatos distintos em média)%n", "união dos quatro", pct(unionRec / n), unionSize / n);
        System.out.printf("%-20s %10s %11s %9s%n", "ranker sobre a união", "—", pct(rRec10 / n), num(rNd10 / n, 3));
        System.out.println();
        System.out.println("Regra de diversidade no re-ranking (no máximo 3 itens do mesmo tópico no top-10):");
        System.out.printf("  só ranker:     %s tópicos distintos no top-10, NDCG@10 %s, CTR online %s%n", num(topicsR / n, 2), num(rNd10 / n, 3), pct(ctrR / n));
        System.out.printf("  + diversidade: %s tópicos distintos no top-10, NDCG@10 %s, CTR online %s%n", num(topicsD / n, 2), num(dNd10 / n, 3), pct(ctrD / n));
    }

    // ------------------------------------------------------------------ 2
    static void offlineOnline(World w, Funnel f, int[] eval) {
        title("2. Offline × online, e o vazamento da divisão aleatória");
        Models.Split r = Models.Split.random(w, SEED + 2);
        int n = eval.length;
        double popT = 0, popR = 0, coT = 0, coR = 0;
        Models.Cooc cr = new Models.Cooc(r);
        int nr = 0;
        for (int u : eval) {
            popT += Models.recall(Models.topK(Models.popular(f.s, u), f.s.seen[u], 10), f.s.test[u]);
            coT += Models.recall(Models.topK(f.cooc.score(f.s.train[u]), f.s.seen[u], 10), f.s.test[u]);
            if (r.test[u].length == 0) continue;
            nr++;
            popR += Models.recall(Models.topK(Models.popular(r, u), r.seen[u], 10), r.test[u]);
            coR += Models.recall(Models.topK(cr.score(r.train[u]), r.seen[u], 10), r.test[u]);
        }
        System.out.println("recall@10            divisão temporal   divisão aleatória (mesma fração)");
        System.out.printf("populares            %16s   %17s%n", pct(popT / n), pct(popR / nr));
        System.out.printf("co-ocorrência        %16s   %17s%n", pct(coT / n), pct(coR / nr));
        System.out.println("A divisão aleatória põe no treino eventos dos dias 50–59: os lançamentos do fim do período já aparecem populares.");
        System.out.println();
        System.out.println("estratégia           recall@10 offline   CTR online (clique = 0,5 × preferência)");
        String[] names = {"populares", "co-ocorrência", "fatoração (BPR)", "conteúdo", "ranker", "melhor possível"};
        double[] off = new double[6], on = new double[6];
        for (int u : eval) {
            Funnel.Cands c = f.candidates(u, f.s.train[u]);
            int[][] lists = new int[6][];
            for (int g = 0; g < 4; g++) lists[g] = Funnel.head(c.perGen[g], 10);
            lists[4] = Funnel.head(f.rank(c, false), 10);
            double[] truth = new double[World.I];
            for (int i = 0; i < World.I; i++) truth[i] = w.aff(u, i);
            lists[5] = Models.topK(truth, f.s.seen[u], 10);
            for (int k = 0; k < 6; k++) { off[k] += Models.recall(lists[k], f.s.test[u]); on[k] += ctr(w, u, lists[k]); }
        }
        for (int k = 0; k < 6; k++) System.out.printf("%-20s %17s   %s%n", names[k], pct(off[k] / n), pct(on[k] / n));
        System.out.println("O log de teste também nasceu da exposição antiga (popularidade × preferência): o offline premia quem imita a exposição.");
    }

    // ------------------------------------------------------------------ 3
    static void coldStart(World w, Funnel f, int[] eval) {
        title("3. Cold start: usuário sem histórico e item sem consumo");
        Models.Split s = f.s;
        int[][] segCount = new int[World.SEG][World.I];
        for (int u = 0; u < World.U; u++) for (int i : s.train[u]) segCount[w.seg[u]][i]++;
        int n = 600;
        System.out.printf("%d usuários da avaliação fingem ser novos: o sistema só vê os primeiros k eventos deles (e o segmento do cadastro).%n%n", n);
        System.out.println("recall@10 com k eventos     k = 0    k = 1    k = 3   k = 10   histórico todo");
        String[] names = {"populares globais", "populares do segmento", "conteúdo + segmento", "funil completo"};
        int[] ks = {0, 1, 3, 10, -1};
        for (int st = 0; st < 4; st++) {
            StringBuilder b = new StringBuilder(String.format("%-26s", names[st]));
            for (int k : ks) {
                double r = 0;
                for (int x = 0; x < n; x++) {
                    int u = eval[x];
                    int[] full = s.train[u];
                    int[] h = k < 0 ? full : java.util.Arrays.copyOf(full, Math.min(k, full.length));
                    boolean[] seenK = new boolean[World.I];
                    for (int i : h) seenK[i] = true;
                    int[] rec;
                    if (st == 0) rec = Models.topK(Models.popular(s, u), seenK, 10);
                    else if (st == 1) rec = Models.topK(toD(segCount[w.seg[u]]), seenK, 10);
                    else if (st == 2) {
                        double[] sc = toD(segCount[w.seg[u]]);
                        double mx = 0;
                        for (double v : sc) mx = Math.max(mx, v);
                        double[] prof = Models.profile(w, h);
                        double a = h.length / (h.length + 3.0);          // confiança cresce com o histórico
                        for (int i = 0; i < World.I; i++) sc[i] = (1 - a) * sc[i] / mx + a * (prof[w.topic[i]] + 0.2 * sc[i] / mx);
                        rec = Models.topK(sc, seenK, 10);
                    } else {
                        if (h.length < full.length) { rec = null; break; }
                        rec = Funnel.head(f.rank(f.candidates(u, h), false), 10);
                    }
                    r += Models.recall(rec, s.test[u]);
                }
                b.append(st == 3 && k >= 0 ? String.format("%9s", "—") : String.format("%9s", pct(r / n)));
            }
            System.out.println(b.toString().replaceAll("\\s+$", ""));
        }
        System.out.println("(o funil completo precisa do histórico para a fatoração e a co-ocorrência; para k pequeno ele cai no segmento)");

        // item novo
        int newItems = 0, testNew = 0, testAll = 0;
        boolean[] isNew = new boolean[World.I];
        for (int i = 0; i < World.I; i++) if (w.release[i] >= World.SPLIT_DAY) { isNew[i] = true; newItems++; }
        for (int u : eval) for (int i : s.test[u]) { testAll++; if (isNew[i]) testNew++; }
        System.out.printf("%nItens lançados nos dias 50–59: %d; são %s dos itens consumidos no teste pelos %d usuários.%n",
                newItems, pct(testNew / (double) testAll), eval.length);
        int[] hitsNew = new int[2], shownNew = new int[2];
        double[] ctr = new double[2];
        for (int u : eval) {
            int[] r = f.rank(f.candidates(u, s.train[u]), false);
            int[] base = Funnel.head(r, 10);
            // vaga de exploração: a 10ª posição vai para o item novo de maior afinidade de tópico (só atributos)
            double[] prof = Models.profile(w, s.train[u]);
            int best = -1;
            for (int i = 0; i < World.I; i++) if (isNew[i] && (best < 0 || prof[w.topic[i]] > prof[w.topic[best]])) best = i;
            int[] expl = base.clone();
            expl[9] = best;
            int[][] lists = {base, expl};
            for (int k = 0; k < 2; k++) {
                for (int i : lists[k]) if (isNew[i]) { shownNew[k]++; if (Models.contains(s.test[u], s.test[u].length, i)) hitsNew[k]++; }
                ctr[k] += ctr(w, u, lists[k]);
            }
        }
        System.out.println("                                    itens novos mostrados   acertos em itens novos   CTR online do top-10");
        System.out.printf("ranker (treinado até o dia 49)      %21d   %22d   %s%n", shownNew[0], hitsNew[0], pct(ctr[0] / eval.length));
        System.out.printf("ranker + 1 vaga para item novo      %21d   %22d   %s%n", shownNew[1], hitsNew[1], pct(ctr[1] / eval.length));
        System.out.println("O item novo não tem contagem, co-ocorrência nem vetor treinado: só os atributos (tópico) o colocam na tela.");
    }

    static double[] toD(int[] a) {
        double[] d = new double[a.length];
        for (int i = 0; i < a.length; i++) d[i] = a[i];
        return d;
    }

    // ------------------------------------------------------------------ 4
    static void feedbackLoop(World w, int[] eval) {
        title("4. Loop de feedback: o sistema só aprende com o que mostra");
        int nu = 500, rounds = 30;
        double pmax = 0;
        for (double p : w.pop) pmax = Math.max(pmax, p);
        // joias: itens bons e pouco expostos (fora do top-300 de popularidade, qualidade ≥ 0,85)
        Integer[] byPop = new Integer[World.I];
        for (int i = 0; i < World.I; i++) byPop[i] = i;
        java.util.Arrays.sort(byPop, (a, b) -> w.pop[a] != w.pop[b] ? Double.compare(w.pop[b], w.pop[a]) : Integer.compare(a, b));
        boolean[] gem = new boolean[World.I];
        int gems = 0;
        for (int r = 300; r < World.I; r++) { int i = byPop[r]; if (w.quality[i] >= 0.85 && w.release[i] == 0) { gem[i] = true; gems++; } }
        // CTR real médio de cada item em cada segmento (o log antigo mediu isso só para o que foi exposto)
        double[][] truth = new double[World.SEG][World.I];
        int[] segN = new int[World.SEG];
        for (int x = 0; x < nu; x++) segN[w.seg[eval[x]]]++;
        for (int x = 0; x < nu; x++) { int u = eval[x], g = w.seg[u]; for (int i = 0; i < World.I; i++) truth[g][i] += w.click(u, i) / segN[g]; }
        System.out.printf("%d usuários, %d rodadas, 10 itens por usuário por rodada. Estimativa de CTR por (segmento, item), a partir do log antigo:%n", nu, rounds);
        System.out.println("cada item tem 200 × popularidade relativa exibições antigas, com o CTR real; sem dado, a estimativa começa em 3% (peso de 20 exibições).");
        System.out.printf("Joias: %d itens de qualidade ≥ 0,85 fora do top-300 de popularidade.%n%n", gems);
        System.out.println("política               CTR rodada 1   CTR médio (30)   CTR rodada 30   itens vistos na rodada 30   Gini das exibições   joias com ≥ 20 exibições");
        String[] names = {"guloso", "ε-guloso (10%)", "UCB"};
        for (int pol = 0; pol < 3; pol++) {
            Random rnd = new Random(SEED + 40 + pol);
            double[][] clk = new double[World.SEG][World.I], imp = new double[World.SEG][World.I];
            for (int g = 0; g < World.SEG; g++) for (int i = 0; i < World.I; i++) {
                imp[g][i] = Math.floor(200 * w.pop[i] / pmax);
                clk[g][i] = Math.round(imp[g][i] * truth[g][i]);
            }
            long[] totImp = new long[World.I];
            double ctr1 = 0, ctrL = 0, ctrSum = 0;
            int distinctL = 0;
            for (int round = 1; round <= rounds; round++) {
                boolean[] shown = new boolean[World.I];
                double[][] score = new double[World.SEG][World.I];
                for (int g = 0; g < World.SEG; g++) {
                    double n = 0;
                    for (int i = 0; i < World.I; i++) n += imp[g][i];
                    for (int i = 0; i < World.I; i++) {
                        double m = (clk[g][i] + 0.03 * 20) / (imp[g][i] + 20);
                        score[g][i] = pol == 2 ? m + 0.02 * Math.sqrt(Math.log(n) / (imp[g][i] + 1)) : m;
                    }
                }
                double pref = 0;
                for (int x = 0; x < nu; x++) {
                    int u = eval[x], g = w.seg[u];
                    int[] top = Models.topK(score[g], null, 10);
                    if (pol == 1) for (int slot = 0; slot < 10; slot++) if (rnd.nextDouble() < 0.1) {
                        int c;
                        do { c = rnd.nextInt(World.I); } while (Models.contains(top, 10, c));
                        top[slot] = c;
                    }
                    for (int i : top) {
                        shown[i] = true; totImp[i]++;
                        imp[g][i]++;
                        pref += w.click(u, i);
                        if (rnd.nextDouble() < w.click(u, i)) clk[g][i]++;
                    }
                }
                double c = pref / (nu * 10.0);
                ctrSum += c;
                if (round == 1) ctr1 = c;
                if (round == rounds) { ctrL = c; for (boolean b2 : shown) if (b2) distinctL++; }
            }
            int gemOk = 0;
            for (int i = 0; i < World.I; i++) if (gem[i] && totImp[i] >= 20) gemOk++;
            System.out.printf("%-22s %12s %16s %15s %27d %20s %24d%n", names[pol], pct(ctr1), pct(ctrSum / rounds), pct(ctrL), distinctL, num(gini(totImp), 3), gemOk);
        }
        System.out.println("CTR = média de 0,5 × preferência dos itens mostrados (o esperado, sem o ruído do sorteio); os cliques sorteados alimentam a estimativa.");
    }

    static double gini(long[] x) {
        long[] a = x.clone();
        java.util.Arrays.sort(a);
        double cum = 0, tot = 0;
        for (int i = 0; i < a.length; i++) { cum += (i + 1) * (double) a[i]; tot += a[i]; }
        int n = a.length;
        return tot == 0 ? 0 : (2 * cum) / (n * tot) - (n + 1.0) / n;
    }

    // ------------------------------------------------------------------ 5
    static void freshness(World w, Funnel f, int[] eval) {
        title("5. Frescor: o que a pessoa faz agora × o que ela fez até ontem");
        Random rnd = new Random(SEED + 50);
        int n = 600;
        // itens de cada tópico ordenados por qualidade: a sessão começa pelos três melhores de um tópico
        System.out.printf("%d sessões. Em 40%% delas a pessoa chega com outra intenção (um tópico fora dos favoritos);%n", n);
        System.out.println("ela clica em 3 itens desse tópico e o sistema recomenda 10. Durante a sessão, a preferência pelo tópico da intenção é 1,0.");
        System.out.println();
        String[] names = {"batch diário (perfil até ontem)", "tempo real (sessão no perfil)"};
        double[][] ctr = new double[2][2];
        int[] cnt = new int[2];
        for (int x = 0; x < n; x++) {
            int u = eval[x];
            boolean shift = rnd.nextDouble() < 0.4;
            int intent;
            if (shift) { do { intent = rnd.nextInt(World.T); } while (intent == w.fav1[u] || intent == w.fav2[u]); }
            else intent = w.fav1[u];
            int[] sess = sessionItems(w, f.s.seen[u], intent, rnd);
            int[] hist = f.s.train[u];
            int[] rt = java.util.Arrays.copyOf(hist, hist.length + 9);
            for (int k = 0; k < 9; k++) rt[hist.length + k] = sess[k % 3];
            int[][] lists = {
                    Funnel.head(f.rank(f.candidates(u, hist), false), 10),
                    Funnel.head(f.rank(f.candidates(u, rt), false), 10)};
            int c = shift ? 1 : 0;
            cnt[c]++;
            for (int k = 0; k < 2; k++) {
                double sc = 0;
                for (int i : lists[k]) sc += 0.5 * w.quality[i] * (w.topic[i] == intent ? 1.0 : w.aff(u, i) / w.quality[i] * (shift ? 0.3 : 1));
                ctr[k][c] += sc / 10;
            }
        }
        System.out.println("CTR online da sessão                 mesma intenção   intenção nova   todas");
        for (int k = 0; k < 2; k++)
            System.out.printf("%-36s %14s %15s %7s%n", names[k], pct(ctr[k][0] / cnt[0]), pct(ctr[k][1] / cnt[1]), pct((ctr[k][0] + ctr[k][1]) / n));
        System.out.println("(numa sessão com intenção nova, os favoritos de sempre valem 30% do normal)");

        System.out.println();
        System.out.println("Training-serving skew: o ranker aprendeu log(1 + contagem); um serviço novo passou a mandar a contagem crua.");
        double nd0 = 0, nd1 = 0, c0 = 0, c1 = 0, pop0 = 0, pop1 = 0;
        int[] top50 = Models.topK(Models.popular(f.s, 0), null, 50);
        for (int x = 0; x < n; x++) {
            int u = eval[x];
            Funnel.Cands c = f.candidates(u, f.s.train[u]);
            int[] a = Funnel.head(f.rank(c, false), 10), b = Funnel.head(f.rank(c, true), 10);
            nd0 += Models.ndcg(a, f.s.test[u], 10); nd1 += Models.ndcg(b, f.s.test[u], 10);
            c0 += ctr(w, u, a); c1 += ctr(w, u, b);
            for (int i : a) if (Models.contains(top50, 50, i)) pop0++;
            for (int i : b) if (Models.contains(top50, 50, i)) pop1++;
        }
        System.out.println("                                NDCG@10   CTR online   itens do top-50 de popularidade no top-10");
        System.out.printf("característica igual ao treino  %7s   %10s   %s%n", num(nd0 / n, 3), pct(c0 / n), num(pop0 / n, 2));
        System.out.printf("contagem crua no serviço        %7s   %10s   %s%n", num(nd1 / n, 3), pct(c1 / n), num(pop1 / n, 2));
        System.out.println("Nenhum erro, nenhuma exceção: o modelo só passou a recomendar o que é popular.");
    }

    static int[] sessionItems(World w, boolean[] seen, int topic, Random rnd) {
        double[] sc = new double[World.I];
        for (int i = 0; i < World.I; i++) sc[i] = w.topic[i] == topic && w.release[i] < World.SPLIT_DAY ? w.quality[i] + 0.1 * rnd.nextDouble() : -1;
        return Models.topK(sc, seen, 3);
    }

    // ------------------------------------------------------------------ 6
    static void serving(World w, Funnel f, int[] eval) {
        title("6. Servir em escala: vetores, ANN e pré-computar × calcular na hora");
        double[][] q = f.mf.q;
        int C = 30;
        // k-means determinístico: centros iniciais = itens 0, 40, 80, ...
        double[][] cen = new double[C][];
        for (int c = 0; c < C; c++) cen[c] = q[c * (World.I / C)].clone();
        int[] asg = new int[World.I];
        for (int it = 0; it < 10; it++) {
            for (int i = 0; i < World.I; i++) {
                int b = 0; double bd = Double.MAX_VALUE;
                for (int c = 0; c < C; c++) { double d = dist2(q[i], cen[c]); if (d < bd) { bd = d; b = c; } }
                asg[i] = b;
            }
            double[][] sum = new double[C][Models.Mf.K];
            int[] cnt = new int[C];
            for (int i = 0; i < World.I; i++) { cnt[asg[i]]++; for (int k = 0; k < Models.Mf.K; k++) sum[asg[i]][k] += q[i][k]; }
            for (int c = 0; c < C; c++) if (cnt[c] > 0) for (int k = 0; k < Models.Mf.K; k++) cen[c][k] = sum[c][k] / cnt[c];
        }
        System.out.printf("Gerador da fatoração: %d itens × %d dimensões. Índice IVF com %d listas (k-means, 10 iterações); consulta = vetor do usuário.%n%n",
                World.I, Models.Mf.K, C);
        System.out.println("busca                    recall@10 vs. exata   produtos internos por consulta");
        int n = 600;
        System.out.printf("exata (força bruta)      %19s   %30d%n", pct(1), World.I);
        for (int probe : new int[] {1, 3, 6, 12}) {
            double rec = 0; long ops = 0;
            for (int x = 0; x < n; x++) {
                double[] pu = f.mf.p[eval[x]];
                int[] exact = Models.topK(f.mf.score(eval[x]), null, 10);
                double[] cs = new double[C];
                for (int c = 0; c < C; c++) cs[c] = Models.dot(pu, cen[c]);
                int[] lists = Models.topK(cs, null, probe);
                boolean[] in = new boolean[C];
                for (int c : lists) in[c] = true;
                double[] sc = new double[World.I];
                for (int i = 0; i < World.I; i++) { if (in[asg[i]]) { sc[i] = Models.dot(pu, q[i]); ops++; } else sc[i] = -1e9; }
                ops += C;
                rec += Models.recall(Models.topK(sc, null, 10), exact);
            }
            System.out.printf("IVF, %2d de %d listas    %19s   %30s%n", probe, C, pct(rec / n), num(ops / (double) n, 0));
        }
        System.out.println();
        System.out.println("Em escala (premissa declarada: 100 milhões de usuários, 50 milhões de itens, vetores de 64 floats):");
        double users = 1e8, items = 5e7;
        System.out.printf("  pré-computar top-200 por noite: %s GB (id de 4 B + nota de 2 B), %s bilhões de recomendações por noite; não vê a sessão (cenário 5)%n",
                num(users * 200 * 6 / 1e9, 0), num(users * 200 / 1e9, 0));
        System.out.printf("  calcular na hora: índice de itens com %s GB de vetores; força bruta = %s bilhões de multiplicações por pedido, por isso ANN%n",
                num(items * 64 * 4 / 1e9, 1), num(items * 64 / 1e9, 1));
    }

    static double dist2(double[] a, double[] b) {
        double d = 0;
        for (int k = 0; k < a.length; k++) { double x = a[k] - b[k]; d += x * x; }
        return d;
    }

    // ------------------------------------------------------------------ utilidades
    static String weights(Funnel f) {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < 4; k++) b.append(k == 0 ? "" : ", ").append(Funnel.FEAT[k]).append(' ').append(num(f.W[k], 2));
        return b.toString();
    }

    static int distinctTopics(World w, int[] items) {
        boolean[] t = new boolean[World.T];
        int n = 0;
        for (int i : items) if (!t[w.topic[i]]) { t[w.topic[i]] = true; n++; }
        return n;
    }

    static double ctr(World w, int u, int[] items) {
        if (items.length == 0) return 0;
        double s = 0;
        for (int i : items) s += w.click(u, i);
        return s / items.length;
    }

    static String pct(double x) {
        return String.format(Locale.ROOT, "%.1f%%", 100 * x).replace('.', ',');
    }

    static String num(double x, int d) {
        return String.format(Locale.ROOT, "%." + d + "f", x).replace('.', ',');
    }

    static Random rng(long s) { return new Random(s); }
}
