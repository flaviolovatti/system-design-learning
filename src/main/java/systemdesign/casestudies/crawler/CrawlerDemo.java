package systemdesign.casestudies.crawler;

import static systemdesign.common.Console.title;

import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Demo do web crawler em 9 cenários, sobre uma web sintética (nada é buscado na internet).
 * Acompanhe a saída junto com docs/casestudies/51-web-crawler.html.
 */
public class CrawlerDemo {

    static final SyntheticWeb WEB = new SyntheticWeb(1_500, 42);

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_politeness();
        scenario3_urlDedup();
        scenario4_contentDedup();
        scenario5_traps();
        scenario6_priority();
        scenario7_workers();
        scenario8_timeouts();
        scenario9_recrawl();
    }

    static Crawler.Stats run(Consumer<Crawler.Config> tweak) {
        return crawler(tweak).run();
    }

    static Crawler crawler(Consumer<Crawler.Config> tweak) {
        Crawler.Config c = new Crawler.Config();
        tweak.accept(c);
        return new Crawler(WEB, c);
    }

    static void scenario1_estimates() {
        title("Cenário 1 — Estimativas: 1 bilhão de páginas por mês");
        double pages = 1e9, seconds = 30 * 86_400.0, kb = 100;
        double perSec = pages / seconds;
        System.out.printf("  %,.0f páginas/s em média · %,.0f no pico (3×)%n", perSec, 3 * perSec);
        System.out.printf("  banda: %,.0f páginas/s × %,.0f KB = %,.1f MB/s (%,.0f Mbit/s)%n", perSec, kb, perSec * kb / 1000, perSec * kb * 8 / 1000);
        System.out.printf("  HTML guardado por mês: %,.0f TB (sem compressão)%n", pages * kb / 1e9);
        double urls = 10 * pages;
        System.out.printf("  URLs conhecidas (10 por página buscada): %,.0f bilhões%n", urls / 1e9);
        System.out.printf("    lembrar todas num HashSet (~100 bytes cada): %,.0f GB · num Bloom filter de 1%%: %,.0f GB%n",
                urls * 100 / 1e9, urls * 9.6 / 8 / 1e9);
        System.out.printf("  com 1 requisição por host a cada 1 s, %,.0f páginas/s pedem pelo menos %,.0f hosts sendo buscados ao mesmo tempo%n", perSec, perSec);
        System.out.println();
        System.out.printf("  a web sintética desta demo: %,d sites, %,d páginas reais, mais 2 armadilhas infinitas%n", WEB.sites, WEB.totalNormalPages());
    }

    static void scenario2_politeness() {
        title("Cenário 2 — Politeness: 20 mil buscas com 200 fetchers em paralelo");
        System.out.printf("  %-30s %10s %9s %22s %18s %12s%n", "", "tempo", "págs/s", "pior host (req/s)", "hosts com >1 req/s", "violações");
        for (boolean polite : new boolean[]{false, true}) {
            Crawler.Stats s = run(c -> c.politeness = polite);
            System.out.printf("  %-30s %9.1fs %9.0f %22d %18s %12s%n", polite ? "fila por host, 1 s entre buscas" : "fila global única",
                    s.elapsedMs / 1000.0, s.pagesPerSecond(), s.maxPerHostPerSecond, fmt(s.hostsOverloaded), fmt(s.politenessViolations));
        }
        System.out.println("  violações = buscas ao mesmo host a menos de 1 s da anterior");
        System.out.println("  » Sem filas por host, os links de uma página apontam quase todos para o mesmo site, e os 200 fetchers caem juntos nele.");
        System.out.println("  » Com politeness, a vazão vem de buscar MUITOS hosts ao mesmo tempo, não de buscar rápido cada um.");
    }

    static void scenario3_urlDedup() {
        title("Cenário 3 — \"Já vi esta URL?\": normalização e memória (20 mil buscas)");
        System.out.printf("  %-34s %14s %16s %16s %12s %10s%n", "", "páginas reais", "buscas repetidas", "URLs descobertas", "memória", "puladas FP");
        record V(String name, Consumer<Crawler.Config> t) { }
        for (V v : new V[]{
                new V("sem normalizar, HashSet", c -> c.normalize = false),
                new V("normalizando, HashSet", c -> { }),
                new V("normalizando, Bloom 1%", c -> { c.urlDedup = Crawler.UrlDedup.BLOOM; c.bloomFpp = 0.01; c.bloomCapacity = 30_000; }),
                new V("normalizando, Bloom 10%", c -> { c.urlDedup = Crawler.UrlDedup.BLOOM; c.bloomFpp = 0.10; c.bloomCapacity = 30_000; })}) {
            Crawler.Stats s = run(v.t());
            System.out.printf("  %-34s %14s %16s %16s %12s %10s%n", v.name(), fmt(s.realPages.size()), fmt(s.duplicateFetches), fmt(s.urlsSeen),
                    kb(s.seenBytes), fmt(s.bloomSkipped));
        }
        System.out.println("  memória do HashSet estimada em 40 bytes + 2 por caractere por URL; Bloom dimensionado para 30 mil URLs");
        System.out.println("  » Sem normalizar, #comentarios, SITE em maiúsculas, :80 e parâmetros trocados viram \"páginas novas\": o orçamento vai para repetições.");
        System.out.println("  » Num falso positivo, o Bloom diz \"já vi\" e a página nunca é buscada. Para um crawler, perder algumas é aceitável;");
        System.out.println("    nunca terminar por falta de memória, não.");
    }

    static void scenario4_contentDedup() {
        title("Cenário 4 — Conteúdo repetido: espelhos e quase duplicatas (20 mil buscas)");
        System.out.printf("  %-18s %16s %16s %20s %14s %16s %18s%n", "", "páginas guardadas", "iguais puladas", "quase iguais puladas", "fusões erradas", "repetidas guardadas", "comparações simhash");
        long distinct = 0;
        for (Crawler.ContentDedup mode : Crawler.ContentDedup.values()) {
            Crawler cr = crawler(c -> c.content = mode);
            Crawler.Stats s = cr.run();
            distinct = s.distinctTexts;
            System.out.printf("  %-18s %16s %16s %20s %14s %16s %18s%n", mode == Crawler.ContentDedup.NONE ? "guardar tudo" : mode == Crawler.ContentDedup.EXACT ? "hash exato" : "hash + simhash",
                    fmt(s.storedPages), fmt(s.exactDupesSkipped), fmt(s.nearDupesSkipped), fmt(s.wrongMerges), fmt(s.storedPages - s.distinctTexts), fmt(cr.simComparisons()));
        }
        System.out.printf("  textos realmente distintos entre as páginas buscadas: %s%n", fmt(distinct));
        System.out.println("  » Espelhos têm o texto idêntico: o hash exato basta. A mesma notícia com outra data no rodapé muda o hash todo;");
        System.out.println("    o simhash muda só uns poucos bits, e a distância de Hamming ≤ 3 pega a maior parte da repetição.");
        System.out.println("  » Algumas escapam: 6 palavras trocadas em 300 às vezes mudam mais de 3 bits. Subir o limiar pega mais e arrisca fundir textos diferentes.");
    }

    static void scenario5_traps() {
        title("Cenário 5 — Armadilhas: calendário infinito e ?sid= em todo link (orçamento de 120 mil buscas)");
        System.out.printf("  %-40s %10s %14s %16s %14s %14s%n", "", "buscas", "páginas reais", "em armadilhas", "/privado/", "terminou?");
        record V(String name, Consumer<Crawler.Config> t) { }
        for (V v : new V[]{
                new V("sem proteção (ignora robots e ?sid)", c -> { c.robots = false; c.stripSession = false; }),
                new V("+ robots.txt e remover ?sid", c -> { }),
                new V("+ no máximo 2.000 páginas por host", c -> c.maxPagesPerHost = 2_000),
                new V("+ profundidade máxima 25", c -> { c.maxPagesPerHost = 2_000; c.maxDepth = 25; })}) {
            Crawler cr = crawler(c -> { c.budget = 120_000; v.t().accept(c); });
            Crawler.Stats s = cr.run();
            boolean ended = s.fetches < 120_000;
            System.out.printf("  %-40s %10s %14s %16s %14s %14s%n", v.name(), fmt(s.fetches), fmt(cr.normalPagesFetched()),
                    fmt(s.trapFetches), fmt(s.disallowed), ended ? "sim, em " + Math.round(s.elapsedMs / 1000.0) + " s" : "não");
        }
        System.out.printf("  páginas reais nos sites normais: %s (algumas só são alcançáveis por links profundos)%n", fmt(WEB.totalNormalPages()));
        System.out.println("  » As armadilhas nunca acabam: sem limites, o crawler termina o que existe e continua para sempre nelas.");
        System.out.println("  » A politeness já limita o estrago a 1 busca por segundo por host; o limite por host faz a fila esvaziar.");
        System.out.println("  » Quem decide quando o crawl termina é o maior site: 1 busca por segundo nele, milhares de páginas.");
        System.out.println("  » O limite por host tem preço: os sites com mais de 2.000 páginas ficam incompletos (38.418 páginas reais em vez de 41.234).");
    }

    static void scenario6_priority() {
        title("Cenário 6 — O que buscar primeiro: BFS × prioridade por links recebidos");
        int topK = WEB.totalNormalPages() / 100;
        System.out.printf("  %-28s", "buscas feitas");
        int[] budgets = {1_000, 2_500, 5_000, 10_000};
        for (int b : budgets) System.out.printf(" %10s", fmt(b));
        System.out.println();
        for (boolean prio : new boolean[]{false, true}) {
            System.out.printf("  %-28s", prio ? "prioridade (links vistos)" : "BFS (ordem de chegada)");
            for (int b : budgets) {
                Crawler cr = crawler(c -> { c.priority = prio; c.budget = b; });
                cr.run();
                System.out.printf(" %9.1f%%", 100 * cr.importantCoverage(topK));
            }
            System.out.println();
        }
        System.out.printf("  %% das %s páginas mais linkadas da web (o 1%% do topo) já buscadas%n", fmt(topK));
        System.out.println("  » Contar quantos links já vimos para cada URL é uma aproximação barata do PageRank: as importantes aparecem um pouco antes.");
        System.out.println("  » O ganho é modesto porque o BFS já começa pelas homes, que são as mais linkadas; ele cresce em webs com mais lixo.");
    }

    static void scenario7_workers() {
        title("Cenário 7 — 8 máquinas: dividir por host × por URL (politeness local a cada máquina)");
        System.out.printf("  %-24s %12s %22s %18s %24s%n", "", "violações", "pior host (req/s)", "hosts com >1 req/s", "buscas por máquina (máx/média)");
        for (Crawler.Partition p : Crawler.Partition.values()) {
            Crawler.Stats s = run(c -> { c.workers = 8; c.partition = p; });
            double avg = Arrays.stream(s.perWorker).average().orElse(0);
            int max = Arrays.stream(s.perWorker).max().orElse(0);
            System.out.printf("  %-24s %12s %22d %18s %24.2f%n", p == Crawler.Partition.HOST ? "hash(host) % 8" : "hash(url) % 8",
                    fmt(s.politenessViolations), s.maxPerHostPerSecond, fmt(s.hostsOverloaded), max / avg);
        }
        System.out.println("  » Com hash da URL, as páginas de um site se espalham pelas 8 máquinas, e cada uma respeita o intervalo só do seu lado:");
        System.out.println("    o site recebe até 8 requisições por segundo. Com hash do host, o host inteiro mora numa máquina.");
    }

    static void scenario8_timeouts() {
        title("Cenário 8 — Sites lentos (5% respondem em 20 a 40 s): o timeout libera o fetcher");
        System.out.printf("  %-18s %10s %10s %12s %24s%n", "timeout", "tempo", "págs/s", "timeouts", "fetchers presos em lentos");
        for (long t : new long[]{60_000, 10_000, 3_000}) {
            Crawler.Stats s = run(c -> c.timeoutMs = t);
            double share = (double) s.slowSlotMs / (s.elapsedMs * 200.0);
            System.out.printf("  %-18s %9.1fs %10.0f %12s %23.1f%%%n", (t / 1000) + " s", s.elapsedMs / 1000.0, s.pagesPerSecond(), fmt(s.timeouts), 100 * share);
        }
        System.out.println("  fetchers presos = fração do tempo dos 200 fetchers gasta esperando sites lentos");
        System.out.println("  » Esperar 40 s por um site lento prende um fetcher que faria ~100 buscas nesse tempo. Aqui as páginas que estouram");
        System.out.println("    o timeout só são contadas; num crawler real, voltam para a fila mais tarde, com backoff (exemplo 08).");
    }

    static void scenario9_recrawl() {
        title("Cenário 9 — Recrawl: 100 mil páginas, 50 mil buscas por dia, de 1 mudança por ano a 1 por hora");
        double[] lambda = Recrawl.rates(100_000, 7);
        Recrawl.Result r = Recrawl.compare(lambda, 50_000);
        System.out.printf("  %-44s %12s%n", "política", "atualizadas");
        System.out.printf("  %-44s %11.1f%%   (Monte Carlo: %.1f%%)%n", "uniforme (cada página a cada 2 dias)", 100 * r.uniform(), 100 * r.simulatedUniform());
        System.out.printf("  %-44s %11.1f%%%n", "proporcional à taxa de mudança", 100 * r.proportional());
        System.out.printf("  %-44s %11.1f%%   (%s páginas nunca revisitadas)%n", "ótima (Lagrange)", 100 * r.optimal(), fmt(r.neverVisited()));
        System.out.println("  atualizadas = fração média do tempo em que a cópia guardada é igual à página");
        System.out.println("  » Proporcional parece intuitivo e é a pior: gasta quase tudo em páginas que mudam a toda hora e nunca ficam atualizadas.");
        System.out.println("  » A ótima desiste das que mudam rápido demais e reforça as do meio. Uniforme fica perto dela e é simples.");
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String kb(long bytes) {
        return bytes >= 1024 * 1024 ? String.format("%.1f MB", bytes / 1048576.0) : String.format("%.0f KB", bytes / 1024.0);
    }
}
