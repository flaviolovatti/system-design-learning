package systemdesign.casestudies.videostreaming;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Estudo de caso: streaming de vídeo sob demanda, de ponta a ponta, em 8 cenários.
 * Acompanhe a saída junto com docs/casestudies/74-video-streaming.html.
 */
public class VideoStreamingDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_resumableUpload();
        scenario3_transcoding();
        scenario4_abr();
        scenario5_oneSession();
        scenario6_segmentSize();
        scenario7_cdn();
        scenario8_storage();
    }

    /** Estimativas com premissas declaradas. */
    static void scenario1_estimates() {
        title("Cenário 1 — Estimativas (premissas declaradas)");
        double uploadsPerDay = 200_000, avgMin = 8, watchedHoursPerDay = 1e9, avgKbps = 2500;
        double ladderKbps = 0;
        for (int b : Abr.LADDER) ladderKbps += b;
        double videoSecPerDay = uploadsPerDay * avgMin * 60;
        double storagePerDayTB = videoSecPerDay * ladderKbps * 1000 / 8 / 1e12;
        double egressTbps = watchedHoursPerDay * 3600 * avgKbps * 1000 / 86400 / 1e12;
        System.out.printf("  premissas: %,.0f uploads/dia de %.0f min · %,.0f horas assistidas/dia · %.1f Mbps em média%n",
                uploadsPerDay, avgMin, watchedHoursPerDay, avgKbps / 1000);
        System.out.printf("  escada de bitrates: %s = %.1f Mbps somando as 5 versões%n", ladder(), ladderKbps / 1000);
        System.out.printf("  vídeo novo por dia: %,.0f horas · armazenamento novo (5 versões): %.0f TB/dia · %.0f PB/ano%n",
                videoSecPerDay / 3600, storagePerDayTB, storagePerDayTB * 365 / 1000);
        System.out.printf("  banda de saída média: %.0f Tbps · no pico (2× a média): %.0f Tbps%n", egressTbps, egressTbps * 2);
        System.out.printf("  saída ÷ entrada: %.0f× (cada hora enviada é assistida muitas vezes)%n",
                watchedHoursPerDay / (videoSecPerDay / 3600));
        System.out.println("  » Ler domina tudo: a saída é o que custa, e por isso a CDN é o centro do desenho.");
    }

    /** Upload de 2 GB numa conexão que cai: recomeçar do zero × retomar por partes. */
    static void scenario2_resumableUpload() {
        title("Cenário 2 — Upload de 2 GB numa conexão que cai (média de 1 queda a cada 300 MB)");
        double file = 2048, chunk = 8, meanMbBetweenDrops = 300, mbps = 20;
        Random r = new Random(7);
        int runs = 2000;
        double restartSent = 0, resumeSent = 0, restartTries = 0, resumeTries = 0;
        for (int i = 0; i < runs; i++) {
            double sent = 0; int tries = 0;
            while (true) {                                   // recomeça do zero a cada queda
                tries++;
                double until = -Math.log(1 - r.nextDouble()) * meanMbBetweenDrops;
                if (until >= file) { sent += file; break; }
                sent += until;
                if (tries > 10_000) break;
            }
            restartSent += sent; restartTries += tries;
            double done = 0; sent = 0; tries = 0;
            while (done < file) {                            // retoma do último pedaço confirmado
                tries++;
                double until = -Math.log(1 - r.nextDouble()) * meanMbBetweenDrops;
                double remaining = file - done;
                if (until >= remaining) { sent += remaining; done = file; break; }
                double confirmed = Math.floor(until / chunk) * chunk;
                sent += until;
                done += confirmed;
            }
            resumeSent += sent; resumeTries += tries;
        }
        System.out.printf("  %-30s %14s %12s %12s%n", "", "enviado (MB)", "tentativas", "tempo a 20 Mbps");
        System.out.printf("  %-30s %,14.0f %12.1f %10.1f min%n", "recomeçar do zero", restartSent / runs, restartTries / runs, restartSent / runs * 8 / mbps / 60);
        System.out.printf("  %-30s %,14.0f %12.1f %10.1f min%n", "retomar em partes de 8 MB", resumeSent / runs, resumeTries / runs, resumeSent / runs * 8 / mbps / 60);
        System.out.println("  » Mesmo protocolo dos exemplos 58 e 59: o arquivo vira partes, e cada parte confirmada não volta a subir.");
    }

    /** Transcodificar um vídeo de 10 min em 5 qualidades. */
    static void scenario3_transcoding() {
        title("Cenário 3 — Transcodificar 10 min de vídeo nas 5 qualidades (premissas de custo declaradas)");
        int video = 600;
        System.out.printf("  %-44s %12s %16s %10s%n", "", "pronto (5)", "assistível 360p", "CPU");
        print("arquivo inteiro, 1 worker", Transcode.wholeFile(video, 1));
        print("arquivo inteiro, 1 worker por qualidade (5)", Transcode.wholeFile(video, 5));
        for (int w : new int[]{8, 64, 512}) print("segmentos de 4 s, " + w + " workers", Transcode.segmented(video, 4, w, false));
        print("segmentos de 4 s, 64 workers, baixas antes", Transcode.segmented(video, 4, 64, true));
        Transcode.Result r = Transcode.segmented(video, 4, 512, false);
        System.out.printf("  maior tarefa: %.0f s (um segmento de 4 s em 1080p) · CPU total igual em todos: %,.0f s%n", r.maxTask(), r.totalCpu());
        System.out.println("  » Dividir em segmentos transforma um job de horas num DAG de 750 tarefas curtas: o limite vira a maior tarefa.");
        System.out.println("  » Se um worker cai, refaz-se só o segmento dele (exemplo 43), não o arquivo inteiro.");
    }

    private static void print(String label, Transcode.Result r) {
        System.out.printf("  %-44s %10s %16s %,8.0f s%n", label, dur(r.makespan()), dur(r.firstPlayable()), r.totalCpu());
    }

    /** ABR: 5 políticas em 200 sessões de 10 min sobre redes que variam. */
    static void scenario4_abr() {
        title("Cenário 4 — Bitrate adaptativo: 200 sessões de 10 min, segmentos de 4 s, rede variável");
        List<Abr.Policy> policies = List.of(new Abr.Fixed(4), new Abr.Fixed(2), new Abr.Throughput(), new Abr.Buffer(), new Abr.Hybrid());
        System.out.printf("  %-14s %10s %14s %12s %12s %12s%n", "política", "início", "travado/sessão", "travadas", "qualidade", "trocas");
        for (Abr.Policy pol : policies) {
            double start = 0, stall = 0, stalls = 0, rate = 0, sw = 0, withStall = 0;
            int n = 200;
            for (int s = 0; s < n; s++) {
                Abr.Player p = Abr.run(pol, Abr.trace(1000 + s, 2400), 600, 4);
                start += p.startup; stall += p.stall; stalls += p.stalls; rate += p.bitrateSum / p.segments; sw += p.switches;
                if (p.stall > 0) withStall++;
            }
            System.out.printf("  %-14s %8.2f s %12.1f s %10.0f%% %9.2f Mbps %10.1f%n", pol.name(), start / n, stall / n,
                    100 * withStall / n, rate / n / 1000, sw / n);
        }
        System.out.println("  travadas = % das sessões com pelo menos uma parada · qualidade = bitrate médio dos segmentos baixados");
        System.out.println("  » Qualidade fixa perde dos dois lados: 1080p trava quase sempre, 480p ainda trava nos túneis e desperdiça a rede boa.");
        System.out.println("  » Só o buffer dá mais qualidade, mas ignora a rede: pede o que o buffer permite mesmo quando a rede caiu, e trava e troca mais.");
        System.out.println("  » O híbrido segue a vazão e usa o buffer só como freio quando ele está baixo: sessões com travada caem de 21% para 6%.");
    }

    /** Uma sessão em detalhe, para o gráfico da página. */
    static void scenario5_oneSession() {
        title("Cenário 5 — Uma sessão em detalhe (rede 42), a cada 20 s");
        double[] bw = Abr.trace(1042, 2400);
        Abr.Player thr = Abr.run(new Abr.Throughput(), bw, 600, 4);
        Abr.Player buf = Abr.run(new Abr.Buffer(), bw, 600, 4);
        Abr.Player fix = Abr.run(new Abr.Fixed(4), bw, 600, 4);
        System.out.printf("  %5s %12s %14s %14s%n", "t", "rede (Mbps)", "pela vazão", "pelo buffer");
        for (int t = 0; t <= 600; t += 20) {
            System.out.printf("  %4ds %12.1f %14s %14s%n", t, bw[t] / 1000, Abr.NAMES[qualityAt(thr, t)], Abr.NAMES[qualityAt(buf, t)]);
        }
        System.out.printf("  travado: fixo 1080p %.1f s · pela vazão %.1f s · pelo buffer %.1f s%n", fix.stall, thr.stall, buf.stall);
    }

    static int qualityAt(Abr.Player p, double t) {
        int q = (int) p.log.get(0)[1];
        for (double[] e : p.log) { if (e[0] <= t) q = (int) e[1]; else break; }
        return q;
    }

    /** Tamanho do segmento: início, reação a uma queda, requisições e latência ao vivo. */
    static void scenario6_segmentSize() {
        title("Cenário 6 — Tamanho do segmento (pela vazão, 200 sessões)");
        System.out.printf("  %-6s %10s %14s %16s %18s%n", "seg.", "início", "travado/sessão", "requisições/10min", "atraso ao vivo*");
        for (double seg : new double[]{2, 4, 6, 10}) {
            double start = 0, stall = 0;
            int n = 200;
            for (int s = 0; s < n; s++) {
                Abr.Player p = Abr.run(new Abr.Throughput(), Abr.trace(1000 + s, 2400), 600, seg);
                start += p.startup; stall += p.stall;
            }
            System.out.printf("  %4.0f s %8.2f s %12.1f s %16.0f %16.0f s%n", seg, start / n, stall / n, Math.ceil(600 / seg), 3 * seg + seg);
        }
        System.out.println("  * premissa: o player ao vivo fica 3 segmentos atrás, mais 1 segmento para codificar e publicar");
        System.out.println("  » Segmento curto começa e reage mais rápido, mas gera mais requisições e comprime pior; o ao vivo de baixa latência usa partes ainda menores.");
    }

    /** CDN: cauda longa, número de PoPs, origin shield e pré-posicionamento. */
    static void scenario7_cdn() {
        title("Cenário 7 — CDN para 100 mil vídeos (Zipf 0,9), 2 milhões de reproduções, 10 PoPs");
        Catalog cat = new Catalog(100_000, 0.9, 11);
        System.out.printf("  cauda longa: top 1%% dos vídeos = %.0f%% das reproduções · top 10%% = %.0f%% · os 50%% menos vistos = %.1f%%%n",
                100 * cat.topShare(1000), 100 * cat.topShare(10_000), 100 * (1 - cat.topShare(50_000)));
        int requests = 2_000_000, pops = 10;
        System.out.printf("  %-44s %10s %14s%n", "", "acerto", "pedidos à origem");
        for (int cap : new int[]{1000, 5000}) {
            Catalog c = new Catalog(100_000, 0.9, 12);
            Catalog.Lru[] edge = new Catalog.Lru[pops];
            for (int i = 0; i < pops; i++) edge[i] = new Catalog.Lru(cap);
            Catalog.Lru shield = new Catalog.Lru(cap * 5);
            long origin = 0, originShield = 0;
            Random r = new Random(3);
            for (int i = 0; i < requests; i++) {
                int v = c.next();
                if (!edge[r.nextInt(pops)].get(v)) {
                    origin++;                                     // sem shield: cada miss vai à origem
                    if (!shield.get(v)) originShield++;           // com shield: só o miss da camada regional
                }
            }
            double hit = 0; for (Catalog.Lru e : edge) hit += e.hitRatio();
            System.out.printf("  %-44s %9.1f%% %,14d%n", String.format("LRU, %,d vídeos por PoP (%.0f%% do catálogo)", cap, cap / 1000.0), 100 * hit / pops, origin);
            System.out.printf("  %-44s %10s %,14d%n", String.format("  + origin shield regional (%,d vídeos)", cap * 5), "", originShield);
            Catalog c2 = new Catalog(100_000, 0.9, 12);
            Catalog.Lru cold = new Catalog.Lru(cap), pre = new Catalog.Lru(cap);
            pre.prefill(cap);
            long staticHits = 0, coldFirst = 0, preFirst = 0;
            int perPop = requests / pops, warm = 5_000;
            for (int i = 0; i < perPop; i++) {
                int v = c2.next();
                boolean a = cold.get(v), b = pre.get(v);
                if (v < cap) staticHits++;                        // estático: só os N mais vistos, a cauda não entra
                if (i < warm) { if (a) coldFirst++; if (b) preFirst++; }
            }
            System.out.printf("  %-44s %9.1f%% %s%n", "  1 PoP, LRU começando vazio", 100 * cold.hitRatio(),
                    String.format("(primeiros %,d pedidos: %.1f%%)", warm, 100.0 * coldFirst / warm));
            System.out.printf("  %-44s %9.1f%% %s%n", "  1 PoP, LRU pré-posicionado com os " + cap, 100 * pre.hitRatio(),
                    String.format("(primeiros %,d pedidos: %.1f%%)", warm, 100.0 * preFirst / warm));
            System.out.printf("  %-44s %9.1f%%%n", "  1 PoP, estático com os " + cap + " (sem admitir a cauda)", 100.0 * staticHits / perPop);
        }
        System.out.println("  » Cada PoP vê só 1/10 do tráfego: a cauda longa quase nunca acerta, e o shield junta esses misses numa camada só.");
        System.out.println("  » No LRU, cada vídeo da cauda visto uma vez expulsa um popular. Encher de madrugada com os populares e não");
        System.out.println("    admitir a cauda (a ideia do Open Connect da Netflix) acerta mais, e já no primeiro minuto.");
    }

    /** Guardar todas as versões × transcodificar sob demanda os vídeos frios. */
    static void scenario8_storage() {
        title("Cenário 8 — Guardar as 5 versões de tudo × só a 480p para os frios (100 mil vídeos, 30 dias)");
        Catalog cat = new Catalog(100_000, 0.9, 21);
        int[] views = new int[100_000];
        int perDay = 200_000;
        for (int d = 0; d < 30; d++) for (int i = 0; i < perDay; i++) views[cat.next()]++;
        int zero = 0, few = 0;
        for (int v : views) { if (v == 0) zero++; if (v < 10) few++; }
        double ladder = 0; for (int b : Abr.LADDER) ladder += b;
        double perVideoGB = 600 * ladder * 1000 / 8 / 1e9;          // 10 min nas 5 versões
        double only480GB = 600 * Abr.LADDER[2] * 1000 / 8 / 1e9;
        double all = 100_000 * perVideoGB;
        double hybrid = (100_000 - few) * perVideoGB + few * only480GB;
        System.out.printf("  em 30 dias: %,d vídeos (%.1f%%) sem nenhuma reprodução · %,d (%.1f%%) com menos de 10%n",
                zero, 100.0 * zero / 100_000, few, 100.0 * few / 100_000);
        System.out.printf("  todas as 5 versões de tudo: %.1f TB%n", all / 1000);
        System.out.printf("  5 versões só para quem teve 10+ reproduções, 480p para o resto: %.1f TB (%.0f%% a menos)%n",
                hybrid / 1000, 100 * (1 - hybrid / all));
        long ondemand = 0;
        for (int v : views) if (v > 0 && v < 10) ondemand++;
        System.out.printf("  custo: %,d vídeos frios assistidos precisariam de transcodificação sob demanda (começam em 480p)%n", ondemand);
        System.out.println("  » A cauda longa paga pouco por byte guardado; transcodificar sob demanda troca disco por CPU e um início um pouco pior.");
    }

    static String ladder() {
        List<String> s = new ArrayList<>();
        for (int i = 0; i < Abr.LADDER.length; i++) s.add(Abr.NAMES[i] + " " + Abr.LADDER[i] / 1000.0);
        return String.join(" · ", s);
    }

    static String dur(double s) {
        return s >= 3600 ? String.format("%.1f h", s / 3600) : s >= 60 ? String.format("%.1f min", s / 60) : String.format("%.0f s", s);
    }
}
