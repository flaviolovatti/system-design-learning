package systemdesign.casestudies.notifications;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;

/**
 * Demo do sistema de notificações em 7 cenários.
 * Acompanhe a saída junto com docs/casestudies/68-notification-system.html.
 */
public class NotificationsDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_dedup();
        scenario3_aggregation();
        scenario4_preferencesAndQuietHours();
        scenario5_priority();
        scenario6_retries();
        scenario7_invalidTokens();
    }

    /** Ordem de grandeza: quantos eventos, por canal, e quanto tempo uma campanha leva. */
    static void scenario1_estimates() {
        title("Cenário 1 — Estimativas (premissas declaradas)");
        long dau = 50_000_000L;
        int perUser = 5;
        long perDay = dau * perUser;
        double avg = perDay / 86_400.0;
        System.out.printf("  %s usuários ativos/dia × %d notificações = %s por dia%n", fmt(dau), perUser, fmt(perDay));
        System.out.printf("  média %s/s · pico (10× a média) %s/s%n", fmt(Math.round(avg)), fmt(Math.round(avg * 10)));
        System.out.printf("  por canal (80%% push, 15%% e-mail, 5%% SMS): %s push · %s e-mail · %s SMS por dia%n",
                fmt(perDay * 80 / 100), fmt(perDay * 15 / 100), fmt(perDay * 5 / 100));
        for (int rate : new int[]{2_000, 10_000, 50_000}) {
            double s = 10_000_000.0 / rate;
            System.out.printf("  campanha para 10 milhões com cota de %s/s no provedor: %.0f min%n", fmt(rate), s / 60);
        }
        System.out.println("  » A cota do provedor, não a sua CPU, costuma ser o gargalo de uma campanha.");
    }

    /** Fila "pelo menos uma vez": o mesmo evento chega duas vezes. Sem chave de idempotência, o usuário recebe dois avisos. */
    static void scenario2_dedup() {
        title("Cenário 2 — Deduplicação: 100 mil eventos, 3% reentregues até 60 s depois");
        Random rnd = new Random(2);
        List<long[]> deliveries = new ArrayList<>();       // {tempo, evento}
        int events = 100_000;
        for (int e = 0; e < events; e++) {
            long t = (long) (rnd.nextDouble() * 600_000);
            deliveries.add(new long[]{t, e});
            if (rnd.nextDouble() < 0.03) deliveries.add(new long[]{t + (long) (rnd.nextDouble() * 60_000), e});
        }
        deliveries.sort((a, b) -> Long.compare(a[0], b[0]));
        int redelivered = deliveries.size() - events;
        System.out.printf("  %s entregas para %s eventos (%s repetidas)%n", fmt(deliveries.size()), fmt(events), fmt(redelivered));
        System.out.printf("  %-26s %16s %18s%n", "", "avisos repetidos", "chaves guardadas");
        System.out.printf("  %-26s %16s %18s%n", "sem deduplicação", fmt(redelivered), "—");
        for (long ttl : new long[]{5_000, 30_000, 600_000}) {
            DedupStore store = new DedupStore(ttl);
            int dup = 0;
            for (long[] d : deliveries) if (!store.firstTime("ev" + d[1] + ":user:push", d[0])) dup++;
            System.out.printf("  %-26s %16s %18s%n", "chave com TTL de " + (ttl >= 60_000 ? ttl / 60_000 + " min" : ttl / 1000 + " s"),
                    fmt(redelivered - dup), fmt(store.peakEntries));
        }
        System.out.println("  » O TTL precisa cobrir o atraso máximo da reentrega; abaixo disso, parte das duplicatas passa.");
    }

    /** Um post viraliza: 300 curtidas em 30 minutos para o mesmo dono. */
    static void scenario3_aggregation() {
        title("Cenário 3 — Agrupamento e limite por usuário: 300 curtidas em 30 min no post da Ana");
        Random rnd = new Random(3);
        double[] likes = new double[300];
        for (int i = 0; i < 300; i++) likes[i] = i < 200 ? rnd.nextDouble() * 600 : 600 + rnd.nextDouble() * 1200;   // segundos
        Arrays.sort(likes);
        System.out.printf("  %-34s %8s %22s%n", "", "pushes", "maior atraso de aviso");
        System.out.printf("  %-34s %8d %22s%n", "um push por curtida", 300, "0 s");
        for (int window : new int[]{60, 300}) {
            int[] r = aggregate(likes, window, Integer.MAX_VALUE);
            System.out.printf("  %-34s %8d %20d s%n", "agrupar em janela de " + (window / 60) + " min", r[0], r[1]);
        }
        int[] capped = aggregate(likes, 60, 4);
        System.out.printf("  %-34s %8d %20s   (+%d curtidas vão para o resumo diário)%n", "janela de 1 min + máx. 4 por hora", capped[0], "—", capped[2]);
        System.out.println("  » O primeiro aviso sai na hora; os seguintes viram \"Bia e mais 12 pessoas curtiram\" no fim da janela.");
    }

    /** Retorna {pushes, maior atraso em s, curtidas que excederam o limite}. Primeiro da janela sai na hora; o resto vai num resumo no fim. */
    static int[] aggregate(double[] likes, int windowSec, int maxPerHour) {
        int pushes = 0, maxDelay = 0, overflow = 0;
        List<Double> sentAt = new ArrayList<>();
        int i = 0;
        while (i < likes.length) {
            double start = likes[i];
            if (allowed(sentAt, start, maxPerHour)) { pushes++; sentAt.add(start); } else overflow++;
            int j = i + 1;
            while (j < likes.length && likes[j] < start + windowSec) j++;
            if (j > i + 1) {
                double end = start + windowSec;
                if (allowed(sentAt, end, maxPerHour)) {
                    pushes++; sentAt.add(end);
                    maxDelay = Math.max(maxDelay, (int) Math.round(end - likes[i + 1]));
                } else overflow += j - i - 1;
            }
            i = j;
        }
        return new int[]{pushes, maxDelay, overflow};
    }

    static boolean allowed(List<Double> sentAt, double t, int maxPerHour) {
        int c = 0;
        for (double s : sentAt) if (s > t - 3600) c++;
        return c < maxPerHour;
    }

    /** Campanha disparada às 12:00 UTC para usuários em vários fusos. */
    static void scenario4_preferencesAndQuietHours() {
        title("Cenário 4 — Preferências e horário de silêncio: campanha às 12:00 UTC para 100 mil usuários");
        double[] offsets = {-3, -5, -6, -8, 0, 1, 5.5, 8, 9};
        double[] weights = {0.40, 0.10, 0.05, 0.05, 0.10, 0.10, 0.05, 0.10, 0.05};
        Random rnd = new Random(4);
        int users = 100_000, optedOut = 0, quiet = 0, sentNow = 0;
        int[] byHour = new int[24];
        for (int u = 0; u < users; u++) {
            double r = rnd.nextDouble(), acc = 0; double off = offsets[0];
            for (int k = 0; k < offsets.length; k++) { acc += weights[k]; if (r < acc) { off = offsets[k]; break; } }
            if (rnd.nextDouble() < 0.07) { optedOut++; continue; }
            double local = ((12 + off) % 24 + 24) % 24;
            boolean inQuiet = local >= 22 || local < 8;
            if (inQuiet) {
                quiet++;
                double wait = ((9 - local) % 24 + 24) % 24;     // até as 9:00 locais
                byHour[(int) Math.floor((12 + wait) % 24)]++;
            } else { sentNow++; byHour[12]++; }
        }
        System.out.printf("  opt-out de marketing: %s (não recebem nada desta campanha)%n", fmt(optedOut));
        System.out.printf("  sem olhar o fuso: %s avisos chegam entre 22h e 8h do horário local (%.1f%% dos enviados)%n",
                fmt(quiet), 100.0 * quiet / (quiet + sentNow));
        System.out.printf("  respeitando o fuso: %s saem agora; %s esperam as 9:00 locais%n", fmt(sentNow), fmt(quiet));
        StringBuilder sb = new StringBuilder("  envios por hora (UTC):");
        for (int h = 0; h < 24; h++) if (byHour[h] > 0) sb.append(String.format(" %02dh=%s", h, fmt(byHour[h])));
        System.out.println(sb);
        System.out.println("  » Código de login e alerta de segurança ignoram o horário de silêncio: são transacionais.");
    }

    /** Uma campanha de 1 milhão enche a fila; códigos de login chegam no meio. */
    static void scenario5_priority() {
        title("Cenário 5 — Prioridade: códigos de login durante uma campanha de 1 milhão (cota de 5.000/s)");
        double rate = 5_000;
        int campaign = 1_000_000;
        Random rnd = new Random(5);
        List<Double> codes = new ArrayList<>();
        double t = 0;
        while (t < 180) { t += -Math.log(1 - rnd.nextDouble()) / 2.0; codes.add(t); }     // 2 códigos/s nos 3 primeiros minutos
        // fila única FIFO: a campanha entrou primeiro; cada item sai em k/rate
        double[] fifo = new double[codes.size()];
        for (int i = 0; i < codes.size(); i++) {
            double depart = Math.max(codes.get(i), (campaign + i + 1) / rate);
            fifo[i] = depart - codes.get(i);
        }
        // filas separadas com prioridade estrita: o código sai no próximo envio livre
        double[] prio = new double[codes.size()];
        double busyUntil = 0;
        for (int i = 0; i < codes.size(); i++) {
            double start = Math.max(codes.get(i), busyUntil);
            double slot = Math.ceil(start * rate) / rate;
            prio[i] = slot + 1 / rate - codes.get(i);
            busyUntil = slot + 1 / rate;
        }
        double campaignEnd = (campaign + codes.size()) / rate;
        System.out.printf("  %s códigos de login chegaram nos 3 primeiros minutos%n", fmt(codes.size()));
        System.out.printf("  %-34s %12s %12s %12s%n", "", "p50", "p99", "máximo");
        System.out.printf("  %-34s %10.1f s %10.1f s %10.1f s%n", "fila única (FIFO)", pct(fifo, 50), pct(fifo, 99), pct(fifo, 100));
        System.out.printf("  %-34s %9.2f ms %9.2f ms %9.2f ms%n", "fila de prioridade separada", pct(prio, 50) * 1000, pct(prio, 99) * 1000, pct(prio, 100) * 1000);
        System.out.printf("  a campanha termina em %.0f s nos dois casos: os códigos só passam na frente%n", campaignEnd);
        System.out.println("  » Um código de 2FA que chega em 3 minutos já expirou. A fila separada custa quase nada à campanha.");
    }

    /** 100 mil envios a um provedor com cota de 2.000/s, 3% de falhas transitórias e 2% de tokens inválidos. */
    static void scenario6_retries() {
        title("Cenário 6 — Retentativas: 100 mil envios, cota de 2.000/s, 3% de falhas transitórias, 2% de tokens inválidos");
        int n = 100_000;
        Set<Integer> invalid = new HashSet<>();
        Random rnd = new Random(6);
        while (invalid.size() < n * 2 / 100) invalid.add(rnd.nextInt(n));
        System.out.printf("  %-36s %10s %10s %10s %14s %14s %10s%n", "", "chamadas", "429", "entregues", "DLQ permanente", "DLQ esgotada", "fim");
        for (boolean careful : new boolean[]{false, true}) {
            Provider p = new Provider(2_000, 0.03, invalid, 60);
            long[] r = runRetries(p, n, invalid, careful, new Random(61));
            System.out.printf("  %-36s %10s %10s %10s %14s %14s %8.0f s%n",
                    careful ? "cota no cliente + backoff + Retry-After" : "10 mil/s, retenta em 100 ms, 5 vezes",
                    fmt(p.calls), fmt(p.rateLimited), fmt(r[0]), fmt(r[1]), fmt(r[2]), r[3] / 1000.0);
        }
        System.out.println("  » Retentar rápido contra um 429 só gera mais 429: o envio vira um ataque ao próprio provedor (exemplo 08).");
        System.out.println("  » Token inválido não é falha transitória: vai direto para a DLQ e o token é removido.");
    }

    /** Retorna {entregues, dlq permanente, dlq por tentativas esgotadas, fim em ms}. */
    static long[] runRetries(Provider p, int n, Set<Integer> invalid, boolean careful, Random rnd) {
        PriorityQueue<double[]> q = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));   // {tempo ms, msg, tentativa}
        double startRate = careful ? 2_000 : 10_000;
        for (int i = 0; i < n; i++) q.add(new double[]{i * 1000.0 / startRate, i, 1});
        long delivered = 0, dlqPerm = 0, dlqExhausted = 0; double end = 0, nextSlot = 0;
        int maxAttempts = careful ? 6 : 5;
        while (!q.isEmpty()) {
            double[] e = q.poll();
            double now = e[0];
            if (careful) {                                   // limitador no cliente: nunca passa da cota
                if (now < nextSlot) { e[0] = nextSlot; q.add(e); continue; }
                nextSlot = now + 1000.0 / 2_000;
            }
            int msg = (int) e[1], attempt = (int) e[2];
            Provider.Result r = p.send(now, msg);
            if (r == Provider.Result.OK) { delivered++; end = Math.max(end, now); continue; }
            if (r == Provider.Result.INVALID_TOKEN && careful) { dlqPerm++; continue; }
            if (attempt >= maxAttempts) {
                if (r == Provider.Result.INVALID_TOKEN) dlqPerm++; else dlqExhausted++;
                continue;
            }
            double delay;
            if (!careful) delay = 100;
            else if (r == Provider.Result.RATE_LIMITED) delay = 1000;                       // Retry-After: 1
            else delay = rnd.nextDouble() * 200 * Math.pow(2, attempt);                       // jitter total
            q.add(new double[]{now + delay, msg, attempt + 1});
        }
        return new long[]{delivered, dlqPerm, dlqExhausted, (long) end};
    }

    /** Campanhas semanais para 1 milhão de dispositivos; 6% dos tokens já estão mortos e 0,5% morrem por semana. */
    static void scenario7_invalidTokens() {
        title("Cenário 7 — Tokens de dispositivo mortos: 4 campanhas semanais para 1 milhão de dispositivos");
        int devices = 1_000_000;
        Random rnd = new Random(7);
        boolean[] dead = new boolean[devices];
        for (int i = 0; i < devices; i++) dead[i] = rnd.nextDouble() < 0.06;
        boolean[] removed = new boolean[devices];
        System.out.printf("  %-8s %26s %30s%n", "semana", "envios inúteis sem limpeza", "envios inúteis limpando o token");
        long wasteNo = 0, wasteYes = 0;
        for (int week = 1; week <= 4; week++) {
            if (week > 1) for (int i = 0; i < devices; i++) if (!dead[i] && rnd.nextDouble() < 0.005) dead[i] = true;
            long a = 0, b = 0;
            for (int i = 0; i < devices; i++) {
                if (dead[i]) a++;
                if (dead[i] && !removed[i]) { b++; removed[i] = true; }
            }
            wasteNo += a; wasteYes += b;
            System.out.printf("  %-8d %26s %30s%n", week, fmt(a), fmt(b));
        }
        System.out.printf("  total em 4 semanas: %s × %s envios que só gastam cota%n", fmt(wasteNo), fmt(wasteYes));
        System.out.println("  » Quando o provedor responde \"token não registrado\", apague o token: na próxima campanha ele já não custa nada.");
    }

    // ---------- helpers ----------

    static double pct(double[] v, double p) {
        double[] s = v.clone(); Arrays.sort(s);
        int i = (int) Math.min(s.length - 1, Math.ceil(p / 100.0 * s.length) - 1);
        return s[Math.max(0, i)];
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
